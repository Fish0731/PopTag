package bnbemu.gm;

import bnbemu.handler.ChangeEquipReqKt;
import bnbemu.handler.EquipChange;
import bnbemu.handler.EquipChangeItem;
import bnbemu.netty.ClientSocket;
import bnbemu.netty.ClientSocketKt;
import bnbemu.netty.Encoder;
import bnbemu.netty.OpcodeManager;
import bnbemu.netty.PKT;
import bnbemu.netty.PKTHandler;
import bnbemu.netty.PKTKt;
import bnbemu.netty.SendPacketBase;
import bnbemu.packet.PracticeKt;
import bnbemu.packet.QuestConfigTableKt;
import bnbemu.packet.SessionListKt;
import bnbemu.packet.UserInventoryKt;
import bnbemu.packet.room.ReturnToRoomKt;
import bnbemu.packet.room.SlotBomberKt;
import bnbemu.server.LocalShop;
import bnbemu.server.LocalShopAccount;
import bnbemu.server.Room;
import bnbemu.server.Slot;
import bnbemu.server.SlotKt;
import bnbemu.server.User;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.AttributeKey;
import kotlin.Pair;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Installs runtime packet hooks for:
 *  - Live ClientSocket tracking
 *  - In-game /gm chat commands (ChatMsg op=18)
 *  - Outbound PracticeBoard (op=136) timer override + auto-reapply of live bomber mods
 *  - Real Monster Item Drops (C141 MonsterDropItemReq -> S183 MonsterDropItem)
 *  - Infinite in-match supplies toggle (C431 LocalSupplyUseReq)
 *  - Live match/level/quest progression hooks (GameResult op=150, MonsterDestroyReq op=137, ShopPurchaseReq op=267, ReturnToRoom op=155)
 */
public final class GmBootstrap {
    public static final Set<ClientSocket> ACTIVE_SOCKETS = ConcurrentHashMap.newKeySet();
    private static final AttributeKey<Boolean> TRACKED_KEY = AttributeKey.valueOf("GM_SOCKET_TRACKED");
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    private static volatile int gmPort = 48080;
    private static volatile int practiceBoardOp = 136;
    private static volatile int gameResultOp = 150;
    private static volatile int returnToRoomOp = 155;
    private static volatile int questConfigTableOp = 78;
    public static final int MONSTER_DROP_SEND_OP = 183;

    /** Item id of the phantom SuperMarid (蓝妹妹) the vanilla stub leaks into bucket 6 / inventory. */
    private static final int PHANTOM_MARID_ITEM = 2082;
    /** How long a just-purchased character card keeps overriding stale bucket-6 snapshot slots. */
    private static final long CARD_PURCHASE_TTL_MS = 5 * 60 * 1000L;

    /**
     * P1-1: last GENUINELY successful character-card purchase per (account, playerSlot, itemId).
     * CA.exe sends the whole bucket-6 snapshot on C273, so without this hint a stale 166 Brown Bear
     * slot would win over the card the player just bought. playerSlot -1 means "any slot" (GM UI buys).
     */
    private record CardPurchase(String accountKey, int playerSlot, int itemId, long atMs) {}
    private static final java.util.List<CardPurchase> CARD_PURCHASES = new java.util.concurrent.CopyOnWriteArrayList<>();

    private GmBootstrap() {}

    /** Records a truly successful unlock-card purchase (in-game C267 or launcher API). */
    public static void recordCardPurchase(String accountKey, int playerSlot, int itemId) {
        if (accountKey == null || accountKey.isBlank() || itemId <= 0) return;
        String norm = normalizeAccountKey(accountKey);
        long now = System.currentTimeMillis();
        CARD_PURCHASES.removeIf(p -> now - p.atMs() > CARD_PURCHASE_TTL_MS);
        CARD_PURCHASES.add(new CardPurchase(norm, playerSlot, itemId, now));
    }

    /** Returns the item id of the newest successful purchase still within the TTL, or -1. */
    public static int recentCardPurchaseItemId(String accountKey, int playerSlot) {
        if (accountKey == null || accountKey.isBlank()) return -1;
        String norm = normalizeAccountKey(accountKey);
        long now = System.currentTimeMillis();
        int found = -1;
        long bestAt = Long.MIN_VALUE;
        for (CardPurchase p : CARD_PURCHASES) {
            if (!p.accountKey().equals(norm)) continue;
            if (now - p.atMs() > CARD_PURCHASE_TTL_MS) continue;
            if (p.playerSlot() >= 0 && playerSlot >= 0 && p.playerSlot() != playerSlot) continue;
            if (p.atMs() > bestAt) {
                bestAt = p.atMs();
                found = p.itemId();
            }
        }
        return found;
    }

    private static String normalizeAccountKey(String accountKey) {
        return accountKey == null ? "" : accountKey.trim().toLowerCase(java.util.Locale.ROOT);
    }

    public static int getGmPort() {
        return gmPort;
    }

    public static void start() {
        if (!STARTED.compareAndSet(false, true)) return;
        gmPort = parsePort(System.getProperty("bnbemu.gmPort", "48080"), 48080);

        CharacterRegistry.installShopCards();
        ClassicMapRegistry.installClassicMaps();

        try {
            installHandlerHooks();
        } catch (Throwable t) {
            System.err.println("[GM] 安装协议钩子失败: " + t);
            t.printStackTrace(System.err);
        }

        GmHttpServer.start(gmPort);
    }

    private static void installHandlerHooks() {
        Map<Integer, String> recvOps = OpcodeManager.INSTANCE.getRecvOps();
        int chatOp = 18;
        int selectBomberOp = 87;
        int createSessionOp = -1;
        int joinSessionOp = -1;
        int createPracticeOp = -1;
        int changeEquipOp = 273;
        int monsterDropOp = 141;
        int monsterDestroyOp = 137;
        int eventItemOp = 149;
        int boxSpawnReportOp = 154;
        int npcEventOp = 156;
        int localSupplyUseOp = 431;
        int shopPurchaseOp = 267;
        int unk302Op = 302;
        int questAction363Op = 363;
        for (Map.Entry<Integer, String> e : recvOps.entrySet()) {
            switch (e.getValue()) {
                case "ChatMsg" -> chatOp = e.getKey();
                case "SelectBomberReq" -> selectBomberOp = e.getKey();
                case "CreateSessionReq" -> createSessionOp = e.getKey();
                case "JoinSessionReq" -> joinSessionOp = e.getKey();
                case "CreatePracticeSessionReq" -> createPracticeOp = e.getKey();
                case "ChangeEquipReq" -> changeEquipOp = e.getKey();
                case "MonsterDropItemReq" -> monsterDropOp = e.getKey();
                case "MonsterDestroyReq" -> monsterDestroyOp = e.getKey();
                case "EventItemReq" -> eventItemOp = e.getKey();
                case "BoxItemSpawnReport" -> boxSpawnReportOp = e.getKey();
                case "NpcEventReq" -> npcEventOp = e.getKey();
                case "LocalSupplyUseReq" -> localSupplyUseOp = e.getKey();
                case "ShopPurchaseReq" -> shopPurchaseOp = e.getKey();
                case "Unk_302" -> unk302Op = e.getKey();
                default -> {}
            }
        }
        try {
            questConfigTableOp = OpcodeManager.INSTANCE.getSendOp(QuestConfigTableKt.Unk78Result().getClass());
        } catch (Throwable ignored) {
            questConfigTableOp = 78;
        }
        try {
            practiceBoardOp = OpcodeManager.INSTANCE.getSendOp(PracticeKt.PracticeBoard(null).getClass());
        } catch (Throwable ignored) {
            practiceBoardOp = 136;
        }
        gameResultOp = 150;
        try {
            Object pkt = bnbemu.packet.room.GameResultKt.GameResult(0, 0, 0, 60, false, java.util.Collections.emptyMap());
            gameResultOp = OpcodeManager.INSTANCE.getSendOp(pkt.getClass());
        } catch (Throwable ignored) {
            gameResultOp = 150;
        }
        try {
            returnToRoomOp = OpcodeManager.INSTANCE.getSendOp(ReturnToRoomKt.ReturnToRoom(0).getClass());
        } catch (Throwable ignored) {
            returnToRoomOp = 155;
        }

        // Register custom S->C GM & Native Quest packets in OpcodeManager's sendOpCache
        OpcodeManager.INSTANCE.getSendOpCache().put(GmTimerSyncPkt.class, practiceBoardOp);
        OpcodeManager.INSTANCE.getSendOpCache().put(GmStatSyncPkt.class, practiceBoardOp);
        OpcodeManager.INSTANCE.getSendOpCache().put(MonsterDropItemPkt.class, MONSTER_DROP_SEND_OP);
        OpcodeManager.INSTANCE.getSendOpCache().put(NativeQuestService.QuestStringTable67Pkt.class, 67);
        OpcodeManager.INSTANCE.getSendOpCache().put(NativeQuestService.QuestSync244Pkt.class, 244);
        OpcodeManager.INSTANCE.getSendOpCache().put(NativeQuestService.QuestSync245Pkt.class, 245);

        final int fChat = chatOp;
        final int fSelectBomber = selectBomberOp;
        final int fCreateSession = createSessionOp;
        final int fJoinSession = joinSessionOp;
        final int fCreatePractice = createPracticeOp;
        final int fChangeEquip = changeEquipOp;
        final int fMonsterDrop = monsterDropOp;
        final int fMonsterDestroy = monsterDestroyOp;
        final int fEventItem = eventItemOp;
        final int fBoxReport = boxSpawnReportOp;
        final int fNpcEvent = npcEventOp;
        final int fSupplyUse = localSupplyUseOp;
        final int fShopBuy = shopPurchaseOp;
        final int fUnk302 = unk302Op;
        final int fQuest363 = questAction363Op;
        final int fQuest43 = 43;

        PKTHandler[] handlers = ClientSocketKt.getHandlerArray();
        int wrapped = 0;
        if (fQuest363 >= 0 && fQuest363 < handlers.length && handlers[fQuest363] == null) {
            handlers[fQuest363] = (buf, client) -> {
                trackSocket(client);
                NativeQuestService.onQuestAction363(buf, client);
            };
        }
        if (fQuest43 < handlers.length && handlers[fQuest43] == null) {
            handlers[fQuest43] = (buf, client) -> {
                trackSocket(client);
                NativeQuestService.onQuestStep43(buf, client);
            };
        }
        for (int op = 0; op < handlers.length; op++) {
            PKTHandler orig = handlers[op];
            if (orig == null) continue;
            final int curOp = op;
            handlers[op] = (buf, client) -> {
                trackSocket(client);
                if (curOp == fChat && tryHandleGmChat(buf, client)) {
                    return;
                }
                if (curOp == fSelectBomber && tryHandleSelectBomber(buf, client)) {
                    return;
                }
                if (curOp == fChangeEquip && tryHandleChangeEquip(buf, client, orig)) {
                    return;
                }
                if ((curOp == fCreateSession || curOp == fJoinSession || curOp == fCreatePractice) && curOp >= 0) {
                    syncClientInitialSuperBombers(client);
                    // P1-6: entering / creating a room opens a brand new room generation, so any delayed GM
                    // task still queued for the previous room or match silently drops itself from here on.
                    GmService.bumpMatchGeneration(curOp == fCreatePractice ? "创建练习对局" : "进入/创建房间");
                }
                if (curOp == fMonsterDrop && tryHandleMonsterDrop(buf, client)) {
                    return;
                }
                if (curOp == fBoxReport && tryHandleBoxReport(buf, client)) {
                    return;
                }
                if (curOp == fQuest43 && NativeQuestService.onQuestStep43(buf, client)) {
                    return;
                }
                if (curOp == fUnk302 && NativeQuestService.onQuestQuery302(buf, client)) {
                    return;
                }
                if (curOp == fEventItem || curOp == fNpcEvent) {
                    NativeQuestService.onGameEventPacket(curOp, client);
                }
                if (curOp == fSupplyUse) {
                    NativeQuestService.onSupplyUsed(client);
                    if (GmService.isInfiniteSupplies()) {
                        // Preserve in-match consumables (Needle/Shield/Dart/Spring) without decrementing stock
                        buf.skipBytes(buf.readableBytes());
                        return;
                    }
                }
                ShopAccountSnapshot shopBefore = (curOp == fShopBuy) ? snapshotShopAccount(client) : null;
                orig.handle(buf, client);
                if (curOp == fCreateSession || curOp == fCreatePractice) {
                    notifyActiveExtendedBomberInRoom(client);
                } else if (curOp == fShopBuy) {
                    // P1-8: only advance quest/progression when the purchase REALLY took effect, and
                    // attribute it to the packet's shopPlayerIndex instead of always 1P.
                    handleShopPurchaseCompleted(client, shopBefore);
                } else if (curOp == fMonsterDestroy) {
                    ProgressionService.onMonsterDestroyed(client);
                }
            };
            wrapped++;
        }
        GmService.log("已挂载实时协议钩子 (" + wrapped + " 处理器, Chat=" + chatOp + ", Board=" + practiceBoardOp + ", Equip=" + changeEquipOp + ", Drop=141->183)");
    }

    public static void trackSocket(ClientSocket client) {
        if (client == null || client.ch == null) return;
        if (Boolean.TRUE.equals(client.ch.attr(TRACKED_KEY).get())) return;
        client.ch.attr(TRACKED_KEY).set(Boolean.TRUE);
        ACTIVE_SOCKETS.add(client);
        client.ch.closeFuture().addListener(f -> ACTIVE_SOCKETS.remove(client));

        try {
            if (client.ch.pipeline().get("gm-outbound") == null) {
                ChannelHandlerContext encCtx = client.ch.pipeline().context(Encoder.class);
                if (encCtx != null) {
                    client.ch.pipeline().addAfter(encCtx.name(), "gm-outbound", new ChannelOutboundHandlerAdapter() {
                        @Override
                        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                            if (msg instanceof PKT pkt && !(pkt instanceof GmTimerSyncPkt) && !(pkt instanceof GmStatSyncPkt)) {
                                try {
                                    int op = OpcodeManager.INSTANCE.getSendOp(pkt.getClass());
                                    if (op == practiceBoardOp) {
                                        GmService.onMatchBoardStarting(client);
                                        Integer overrideSec = GmService.resolveOutboundBoardTimeLimitSec();
                                        if (overrideSec != null) {
                                            PKT replaced = PracticeKt.PracticeBoard(overrideSec);
                                            GmService.log("已同步开局计时 PracticeBoard (raw=0x" + Integer.toHexString(overrideSec) + ")");
                                            super.write(ctx, replaced, promise);
                                            return;
                                        }
                                    } else if (op == gameResultOp) {
                                        ProgressionService.onGameResultSent(client);
                                        NativeQuestService.onGameResultSent(client);
                                    } else if (op == returnToRoomOp) {
                                        ctx.executor().schedule(() -> ProgressionService.flushPendingNotices(client), 750, TimeUnit.MILLISECONDS);
                                    } else if (op == questConfigTableOp && NativeQuestService.isNativeQuestEnabled()) {
                                        // Push S67 (qstr.ssd Chinese quest dictionary) BEFORE S78 so CQuestStringMan is ready!
                                        super.write(ctx, NativeQuestService.buildQuestStringTable67(), ctx.newPromise());
                                        super.write(ctx, NativeQuestService.buildQuestTable(), promise);
                                        ctx.executor().execute(() -> {
                                            if (client.ch != null && client.ch.isActive()) {
                                                client.send(NativeQuestService.buildQuestSync244(client));
                                            }
                                        });
                                        return;
                                    } else if (op == 198 && isDefaultGhostInventoryPacket(pkt)) {
                                        // Suppress phantom 2082 (SuperMarid) from UserInventory$default stub on JoinSessionReq
                                        PKT emptyInv = UserInventoryKt.UserInventory(List.of(List.of(), List.of()));
                                        super.write(ctx, emptyInv, promise);
                                        return;
                                    } else if (op == 198) {
                                        // GMT8 P0-6: CA.exe 0x0065d55f skips the slot==0xFF test for category 0x10
                                        // (character card) entries, so it caches EVERY cat==16 entry - including
                                        // unequipped bag entries at slot 255 - into bucket 6. The server therefore
                                        // only ever ships character cards that really sit in an equipped slot, and
                                        // also drops the unowned phantom 2082 (P1-1, folded into the same filter).
                                        PKT sanitized = sanitizeOutboundUserInventory(pkt, client);
                                        if (sanitized != pkt) {
                                            super.write(ctx, sanitized, promise);
                                            return;
                                        }
                                    }
                                } catch (Throwable ignored) {}
                            }
                            super.write(ctx, msg, promise);
                        }
                    });
                }
            }
        } catch (Throwable t) {
            System.err.println("[GM] 挂载出站钩子失败: " + t.getMessage());
        }
    }

    /**
     * Before entering/creating a lobby or waiting room, resolve each user's authoritative
     * bomberId from persistent equipment:
     *  - If an extended character card (slot >= 152) is equipped -> activates that extended character.
     *  - Otherwise upgrades/downgrades base (0..7) <-> native super (slot 144..151) cleanly so
     *    equipping AND unequipping super cards both take effect immediately without stale state!
     */
    private static void syncClientInitialSuperBombers(ClientSocket client) {
        if (client == null) return;
        try {
            for (User u : client.getUsers()) {
                if (u == null) continue;
                int cur = u.getSelectedBomber();
                int resolved = CharacterRegistry.resolveEffectiveBomber(u.getAccountKey(), cur);
                if (resolved != cur && CharacterRegistry.ownsCharacter(u.getAccountKey(), resolved)) {
                    u.setSelectedBomber(resolved);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void notifyActiveExtendedBomberInRoom(ClientSocket client) {
        if (client == null || client.ch == null) return;
        try {
            User u = client.getUsers().isEmpty() ? null : client.getUsers().get(0);
            if (u == null) return;
            CharacterRegistry.CharDef def = CharacterRegistry.findByBomberId(u.getSelectedBomber());
            if (def == null || !"extended".equals(def.tier())) return;
            String msg = "[角色生效] 当前已穿戴「" + def.name() + "」；点右侧头像可随时切回常规角色";
            client.ch.eventLoop().schedule(() -> {
                if (client.ch != null && client.ch.isActive() && !GmService.isMatchRunning()) {
                    GmService.safeSendStageNotice(client, msg);
                }
            }, 450, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {}
    }

    private static boolean tryHandleSelectBomber(ByteBuf buf, ClientSocket client) {
        if (buf.readableBytes() != 2) return false;
        int saved = buf.readerIndex();
        try {
            int slotId = PKTKt.getDecode1(buf);
            int requestedBomberId = PKTKt.getDecode1(buf);
            Slot[] slots = Room.INSTANCE.getSlots();
            Slot slot = (slotId >= 0 && slotId < slots.length) ? slots[slotId] : null;
            User slotUser = slot != null ? slot.getUser() : null;
            if (slotUser != null && slotUser.getC() != client) {
                buf.readerIndex(saved);
                return false;
            }
            User user = slotUser != null ? slotUser
                : (slotId >= 0 && slotId < client.getUsers().size() ? client.getUsers().get(slotId) : null);
            if (user == null || !CharacterRegistry.isValidBomberId(requestedBomberId)) {
                buf.readerIndex(saved);
                return false;
            }
            if (GmService.isMatchRunning()) {
                buf.skipBytes(buf.readableBytes());
                // P1-1: CA.exe blocks its 3x3 grid behind a "waiting for S105" lock; every rejection
                // path must echo the CURRENT character back as SlotBomber to release it.
                releaseSelectBomberLock(client, slotId, user, null);
                return true;
            }

            // CA.exe 0x0051ca32 always sends base ID (0..7) when clicking the right-side 3x3 grid,
            // while drawing the equipped super card from equipSlot = 144 + baseId (0x00672024).
            // Mirror that resolution here so left room slot and right 3x3 grid stay 100% synced!
            int bomberId = requestedBomberId;
            if (requestedBomberId >= 0 && requestedBomberId <= 7) {
                int superId = CharacterRegistry.resolveEquippedBomberForBase(user.getAccountKey(), requestedBomberId);
                if (superId != requestedBomberId && CharacterRegistry.ownsCharacter(user.getAccountKey(), superId)) {
                    bomberId = superId;
                }
            }

            CharacterRegistry.CharDef def = CharacterRegistry.findByBomberId(bomberId);
            if (def != null && def.experimental()) {
                buf.skipBytes(buf.readableBytes());
                GmService.safeSendStageNotice(client, "[角色隔离] 「" + def.name() + "」" + def.stabilityNote());
                releaseSelectBomberLock(client, slotId, user, null);
                return true;
            }
            // P1-1: validate OWNERSHIP FIRST - never clear the equipped extended card and then reject,
            // which left the account unequipped while the client still showed the old character.
            if (!CharacterRegistry.ownsCharacter(user.getAccountKey(), bomberId)) {
                buf.skipBytes(buf.readableBytes());
                String cName = def != null ? def.name() : ("角色#" + bomberId);
                GmService.safeSendStageNotice(client, "[角色锁定] 「" + cName + "」尚未购买解锁卡，请先前往商城或 GM 角色馆购卡解锁");
                releaseSelectBomberLock(client, slotId, user, null);
                return true;
            }

            // Only now (a legitimate switch to an owned base/super/random character) clear any equipped
            // extended card (slots >= 152) so the 3x3 grid choice stays consistent.
            boolean clearedExt = CharacterRegistry.clearEquippedExtendedCards(user.getAccountKey());
            if (clearedExt) {
                try {
                    user.applyAccount(LocalShop.INSTANCE.getStore().account(user.getAccountKey()));
                } catch (Throwable ignored) {}
            }

            if (bomberId != CharacterRegistry.RANDOM_BOMBER) {
                user.setSelectedBomber(bomberId);
            }
            if (slot != null) {
                SlotKt.setBomber(slot, bomberId);
            }
            PKT pkt = SlotBomberKt.SlotBomber(slotId, bomberId);
            if (Room.INSTANCE.getUniqueClients().iterator().hasNext()) {
                Room.INSTANCE.BC(pkt);
            } else {
                client.send(pkt);
            }
            return true;
        } catch (Throwable t) {
            buf.readerIndex(saved);
            return false;
        }
    }

    /**
     * P1-1: echoes the user's current character back as SlotBomber (S105) for the requested slot so the
     * native client releases its "selecting character" waiting lock after any rejected C87 request.
     */
    private static void releaseSelectBomberLock(ClientSocket client, int slotId, User user, String notice) {
        try {
            int current = user != null ? user.getSelectedBomber() : 0;
            if (current < 0) current = 0;
            PKT pkt = SlotBomberKt.SlotBomber(slotId, current);
            if (Room.INSTANCE.getUniqueClients().iterator().hasNext()) {
                Room.INSTANCE.BC(pkt);
            } else if (client != null) {
                client.send(pkt);
            }
            if (notice != null && !notice.isBlank()) {
                GmService.safeSendStageNotice(client, notice);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Intercepts C273 ChangeEquipReq to:
     * 1) Persist extended character cards (equipSlot >= 152) cleanly as a single active card in
     *    equipment[0] (auto-unequipping any previously active extended card) AND support unequipping
     *    (itemId == 0) to restore the player cleanly back to their base/super character!
     * 2) Keep user.selectedBomber & room slot synchronized when equipping OR unequipping native
     *    super cards in equipSlot 144..151 (base chars 0..7).
     */
    private static boolean tryHandleChangeEquip(ByteBuf buf, ClientSocket client, PKTHandler orig) {
        int saved = buf.readerIndex();
        try {
            EquipChange change = ChangeEquipReqKt.decodeEquipChange(buf.slice());
            if (change == null) return false;
            int playerIdx = change.getSlotIndex();
            if (playerIdx < 0 || playerIdx >= client.getUsers().size()) return false;
            User user = client.getUsers().get(playerIdx);
            if (user == null) return false;
            String accountKey = user.getAccountKey();

            List<EquipChangeItem> items = change.getItems();
            boolean hasExtendedCard = false;
            boolean hasNativeSuperSlot = false;
            List<Integer> clearedExtSlots = new ArrayList<>();
            List<Integer> candidateExtItemIds = new ArrayList<>();
            List<Pair<Integer, Integer>> safePairs = new ArrayList<>();
            for (EquipChangeItem it : items) {
                int eqSlot = it.getEquipSlot();
                int itemId = it.getItemId();
                // Drop phantom 2082 (SuperMarid) equip requests if account doesn't actually own 2082
                if (itemId == PHANTOM_MARID_ITEM && !CharacterRegistry.ownsCharacter(accountKey, 10)) {
                    hasExtendedCard = true;
                    continue;
                }
                CharacterRegistry.CharDef card = itemId > 0 ? CharacterRegistry.findByCardItemId(itemId) : null;
                if (eqSlot >= 152 || (card != null && !"super".equals(card.tier()))) {
                    hasExtendedCard = true;
                    if (itemId == 0 && eqSlot >= 152) {
                        clearedExtSlots.add(eqSlot);
                    } else if (card != null && !card.experimental()
                            && CharacterRegistry.ownsCharacter(accountKey, card.bomberId())) {
                        if (!candidateExtItemIds.contains(itemId)) candidateExtItemIds.add(itemId);
                    }
                } else {
                    if (eqSlot >= 144 && eqSlot <= 151) {
                        hasNativeSuperSlot = true;
                    }
                    safePairs.add(new Pair<>(eqSlot, itemId));
                }
            }

            if (!hasExtendedCard && !hasNativeSuperSlot) {
                return false; // Normal equipment (clothes/bomb/needle/etc.) -> let orig handle untouched
            }

            if (hasExtendedCard) {
                buf.skipBytes(buf.readableBytes());
                applyExtendedCardSnapshot(client, user, playerIdx, accountKey, clearedExtSlots, candidateExtItemIds, safePairs);
                return true;
            }

            // Native super card equip/unequip (equipSlot 144..151): let orig persist, then sync room slot!
            orig.handle(buf, client);
            try {
                user.applyAccount(LocalShop.INSTANCE.getStore().account(user.getAccountKey()));
            } catch (Throwable ignored) {}
            syncUserNativeSuperAfterEquip(user);
            return true;
        } catch (Throwable t) {
            buf.readerIndex(saved);
            return false;
        }
    }

    /**
     * P1-1: CA.exe sends the whole bucket-6 extended-card snapshot on C273, including stale positive
     * slots for cards the account does not want anymore. Decision order (first match wins):
     *   1) a card bought successfully within the TTL and present in the snapshot -> select it
     *   2) an explicit 0 for the slot that currently holds the equipped extended card -> unequip,
     *      never pulled back by the remaining residual positive slots
     *   3) exactly one card that is not currently equipped -> select that new card
     *   4) otherwise keep the account's authoritative card and resend S198 (no blind "last item wins",
     *      which is what made 166 布朗熊 constantly overwrite a just-bought 海盗船长)
     */
    private static void applyExtendedCardSnapshot(
        ClientSocket client,
        User user,
        int playerIdx,
        String accountKey,
        List<Integer> clearedExtSlots,
        List<Integer> candidateExtItemIds,
        List<Pair<Integer, Integer>> safePairs
    ) {
        LocalShopAccount acc = LocalShop.INSTANCE.getStore().account(accountKey);
        Map<Integer, Integer> eq0 = acc.getEquipment().get(0);

        int currentExtItemId = 0;
        int currentExtSlot = -1;
        if (eq0 != null) {
            for (Map.Entry<Integer, Integer> e : eq0.entrySet()) {
                if (e.getKey() == null || e.getKey() < 152 || e.getValue() == null || e.getValue() <= 0) continue;
                CharacterRegistry.CharDef c = CharacterRegistry.findByCardItemId(e.getValue());
                if (c != null && "extended".equals(c.tier()) && !c.experimental()) {
                    currentExtItemId = e.getValue();
                    currentExtSlot = e.getKey();
                }
            }
        }

        int decision = decideExtendedCardAction(
            accountKey, playerIdx, clearedExtSlots, candidateExtItemIds, currentExtItemId, currentExtSlot);
        int chosen = Math.max(0, decision);
        boolean explicitUnequip = decision == 0;

        try {
            if (explicitUnequip) {
                List<Pair<Integer, Integer>> changes = new ArrayList<>(safePairs);
                for (int slot : clearedExtSlots) {
                    if (eq0 != null && eq0.get(slot) != null && eq0.get(slot) > 0) {
                        changes.add(new Pair<>(slot, 0));
                    }
                }
                GmService.validateEquipmentChange(acc, changes);
                LocalShopAccount next = LocalShop.INSTANCE.getStore().changeEquipment(accountKey, 0, changes);
                user.applyAccount(next);
                int restored = CharacterRegistry.resolveEffectiveBomber(accountKey, user.getSelectedBomber());
                String rname = bomberName(restored);
                if (!GmService.isMatchRunning()) {
                    user.setSelectedBomber(restored);
                    syncRoomSlotForUser(user, restored);
                }
                GmService.log("卸下扩展角色解锁卡 account=" + accountKey + " restored=" + restored + " (" + rname + ")");
                GmService.safeSendStageNotice(client, "[角色解锁卡] 已卸下扩展角色卡，恢复为「" + rname + "」");
                return;
            }

            if (chosen > 0) {
                CharacterRegistry.CharDef card = CharacterRegistry.findByCardItemId(chosen);
                if (card == null) return;
                if (chosen == currentExtItemId) {
                    // Already authoritative -> only apply any companion non-card changes.
                    applyCompanionEquipment(acc, user, accountKey, safePairs);
                    resendAuthoritativeInventory(accountKey, user, playerIdx);
                    return;
                }
                LocalShopAccount next = CharacterRegistry.equipSingleExtendedCard(
                    accountKey, card.equipSlot(), chosen, safePairs
                );
                user.applyAccount(next);
                if (!GmService.isMatchRunning()) {
                    user.setSelectedBomber(card.bomberId());
                    syncRoomSlotForUser(user, card.bomberId());
                }
                GmService.log("穿戴扩展角色解锁卡 account=" + accountKey + " slot=" + card.equipSlot()
                    + " bomber=" + card.bomberId() + " (" + card.name() + ")");
                GmService.safeSendStageNotice(client, "[角色解锁卡] 已穿戴「" + card.name() + "」，进入房间即可自动生效！");
                return;
            }

            // No explicit intent: keep the account's authoritative extended card and rewrite bucket 6
            // from truth (CA.exe clears buckets 4..12 on S198), so residual snapshot slots cannot win.
            applyCompanionEquipment(acc, user, accountKey, safePairs);
            resendAuthoritativeInventory(accountKey, user, playerIdx);
        } catch (Throwable t) {
            GmService.log("[角色解锁卡] 处理 C273 快照失败 account=" + accountKey + " -> " + t);
        }
    }

    /**
     * P1-1 pure decision rule for a C273 bucket-6 extended-card snapshot.
     *
     * @return &gt;0 = equip that card item id, 0 = explicit unequip of the equipped card,
     *         -1 = no explicit intent - keep the account's authoritative card.
     */
    public static int decideExtendedCardAction(
        String accountKey,
        int playerSlot,
        List<Integer> clearedExtSlots,
        List<Integer> candidateExtItemIds,
        int currentExtItemId,
        int currentExtSlot
    ) {
        List<Integer> candidates = candidateExtItemIds == null ? List.of() : candidateExtItemIds;
        List<Integer> cleared = clearedExtSlots == null ? List.of() : clearedExtSlots;

        // 1) A card bought successfully within the TTL always wins over stale residual slots.
        int recent = recentCardPurchaseItemId(accountKey, playerSlot);
        if (recent > 0 && candidates.contains(recent)) {
            return recent;
        }
        // 2) An explicit 0 for the slot that currently holds the equipped card means unequip.
        if (currentExtItemId > 0 && currentExtSlot >= 0 && cleared.contains(currentExtSlot)) {
            return 0;
        }
        // 3) Exactly one card that is not currently equipped = the new intent.
        List<Integer> fresh = new ArrayList<>();
        for (int id : candidates) {
            if (id != currentExtItemId && !fresh.contains(id)) fresh.add(id);
        }
        if (fresh.size() == 1) {
            return fresh.get(0);
        }
        // 4) Ambiguous/absent intent: never "last item wins" - keep the authoritative card.
        return -1;
    }

    private static void applyCompanionEquipment(
        LocalShopAccount acc, User user, String accountKey, List<Pair<Integer, Integer>> safePairs
    ) {
        if (safePairs == null || safePairs.isEmpty()) return;
        GmService.validateEquipmentChange(acc, safePairs);
        LocalShopAccount next = LocalShop.INSTANCE.getStore().changeEquipment(accountKey, 0, safePairs);
        user.applyAccount(next);
    }

    /** Sends the authoritative S198 + current SlotBomber so CA.exe drops every stale bucket-6 slot. */
    private static void resendAuthoritativeInventory(String accountKey, User user, int playerIdx) {
        try {
            LocalShopAccount authoritative = LocalShop.INSTANCE.getStore().account(accountKey);
            int keepBomber = CharacterRegistry.resolveEffectiveBomber(accountKey, user.getSelectedBomber());
            if (!GmService.isMatchRunning()) {
                user.setSelectedBomber(keepBomber);
            }
            GmService.syncOnlineEquipmentAndBomber(accountKey, authoritative, keepBomber, null);
        } catch (Throwable t) {
            GmService.log("[角色解锁卡] 回发权威库存失败 account=" + accountKey + " slot=" + playerIdx + " -> " + t);
        }
    }

    private static String bomberName(int bomberId) {
        CharacterRegistry.CharDef d = CharacterRegistry.findByBomberId(bomberId);
        return d != null ? d.name() : ("角色#" + bomberId);
    }

    private static void syncUserNativeSuperAfterEquip(User user) {
        if (user == null || GmService.isMatchRunning()) return;
        int cur = user.getSelectedBomber();
        int resolved = CharacterRegistry.resolveEffectiveBomber(user.getAccountKey(), cur);
        if (resolved != cur) {
            user.setSelectedBomber(resolved);
            syncRoomSlotForUser(user, resolved);
        }
    }

    private static void syncRoomSlotForUser(User user, int bomberId) {
        try {
            Slot[] slots = Room.INSTANCE.getSlots();
            for (int i = 0; i < slots.length; i++) {
                if (slots[i] != null && slots[i].getUser() == user) {
                    SlotKt.setBomber(slots[i], bomberId);
                    Room.INSTANCE.BC(SlotBomberKt.SlotBomber(i, bomberId));
                    Room.INSTANCE.refreshWaitingAppearance(user);
                    return;
                }
            }
        } catch (Throwable ignored) {}
    }

    private static boolean tryHandleBoxReport(ByteBuf buf, ClientSocket client) {
        if (buf.readableBytes() < 4 || GmService.getGodMask() == 0) return false;
        int saved = buf.readerIndex();
        try {
            int slotId = PKTKt.getDecode2(buf);
            int action = PKTKt.getDecode2(buf);
            if (action == 5 && slotId >= 0 && slotId < 8 && (GmService.getGodMask() & (1 << slotId)) != 0) {
                buf.skipBytes(buf.readableBytes());
                GmService.log("[真无敌兜底] 已拦截 C154 阵亡上报 slot=" + slotId);
                return true;
            }
        } catch (Throwable ignored) {}
        buf.readerIndex(saved);
        return false;
    }

    private static boolean tryHandleMonsterDrop(ByteBuf buf, ClientSocket client) {
        if (!GmService.isMonsterDropsEnabled() || buf.readableBytes() != 3) return false;
        int saved = buf.readerIndex();
        try {
            int itemType = PKTKt.getDecode1(buf);
            int row = PKTKt.getDecode1(buf);
            int col = PKTKt.getDecode1(buf);
            GmService.spawnMonsterDrop(itemType, row, col);
            return true;
        } catch (Throwable t) {
            buf.readerIndex(saved);
            return false;
        }
    }

    private static boolean tryHandleGmChat(ByteBuf buf, ClientSocket client) {
        int savedIndex = buf.readerIndex();
        try {
            if (buf.readableBytes() < 4) return false;
            PKTKt.getDecode1(buf); // chatType
            PKTKt.getDecode1(buf); // constant 1
            int len = PKTKt.getDecode2(buf);
            if (len <= 0 || len > buf.readableBytes()) {
                buf.readerIndex(savedIndex);
                return false;
            }
            byte[] token = new byte[len];
            buf.readBytes(token);
            String text = SessionListKt.decodeName(token);
            if (text == null) {
                buf.readerIndex(savedIndex);
                return false;
            }
            String trimmed = text.trim();
            if (!trimmed.startsWith("/") && !trimmed.startsWith("／")) {
                buf.readerIndex(savedIndex);
                return false;
            }
            GmService.log("收到游戏内指令: " + trimmed);
            String reply = GmService.executeChatCommand(client, trimmed);
            GmService.safeSendStageNotice(client, reply);
            return true;
        } catch (Throwable t) {
            buf.readerIndex(savedIndex);
            return false;
        }
    }

    private static boolean isDefaultGhostInventoryPacket(PKT pkt) {
        try {
            java.lang.reflect.Field f = pkt.getClass().getDeclaredField("$inventories$inlined");
            f.setAccessible(true);
            Object val = f.get(pkt);
            if (val instanceof List<?> invs && !invs.isEmpty()) {
                return invs.get(0) == UserInventoryKt.getDEFAULT_USER_INVENTORY_ITEMS();
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * GMT8 P0-6: rebuilds the outbound S198 UserInventory so CA.exe never caches a character card that is not
     * actually equipped.
     *
     * <p>Root cause (CA.exe 0x0065d55f, S198 UserInventory item insert): after the {@code category == 0x10}
     * (character card) test at 0x0065d5ac it jumps straight to 0x0065d686, skipping the {@code slot == 0xFF}
     * (bag / not equipped) branch at 0x0065d61f. Every cat==16 entry is therefore pushed into bucket 6
     * ({@code [CUserInventory + 0x70a0 + subIdx*0xc8]}) even when slot is 255, so after unequipping a super
     * card the bucket-6 slot stays populated and 0x0065975c(baseSlot) keeps returning the super id.</p>
     *
     * <p>So for every inventory list: drop the unowned phantom 2082 (P1-1), and keep a character card only when
     * its slot is a real equip slot (144..167) that the player's authoritative account still maps to that exact
     * item id. Everything is rebuilt through {@code UserInventoryKt.UserInventory} when anything was removed.</p>
     *
     * @return the original packet when nothing had to be filtered, otherwise a freshly built S198
     */
    public static PKT sanitizeOutboundUserInventory(PKT pkt, ClientSocket client) {
        List<?> invs = readInventories(pkt);
        if (invs == null) return pkt;
        List<User> users = client == null ? List.of() : client.getUsers();
        List<List<bnbemu.packet.UserInventoryEntry>> rebuilt = new ArrayList<>();
        boolean changed = false;
        for (int invIdx = 0; invIdx < invs.size(); invIdx++) {
            List<bnbemu.packet.UserInventoryEntry> kept = new ArrayList<>();
            LocalShopAccount acc = inventoryOwnerAccount(users, invIdx);
            java.util.Map<Integer, Integer> equipped = equippedSlots(acc);
            boolean ownsPhantom = acc != null && acc.getItems().containsKey(PHANTOM_MARID_ITEM);
            Object raw = invs.get(invIdx);
            if (raw instanceof List<?> entries) {
                for (Object o : entries) {
                    if (!(o instanceof bnbemu.packet.UserInventoryEntry entry)) continue;
                    int itemId = entry.getItemId();
                    if (itemId == PHANTOM_MARID_ITEM && !ownsPhantom) {
                        changed = true;
                        continue;
                    }
                    if (CharacterRegistry.findByCardItemId(itemId) != null) {
                        int slot = entry.getSlot();
                        boolean equippedSlot = slot >= 144 && slot <= 167;
                        Integer equippedId = equipped.get(slot);
                        if (!equippedSlot || equippedId == null || equippedId != itemId) {
                            changed = true;
                            continue;
                        }
                    }
                    kept.add(entry);
                }
            }
            rebuilt.add(kept);
        }
        if (!changed) return pkt;
        return UserInventoryKt.UserInventory(rebuilt);
    }

    /** Reads the {@code inventories} list out of a UserInventory packet (Kotlin inlined field). */
    private static List<?> readInventories(PKT pkt) {
        for (java.lang.reflect.Field f : pkt.getClass().getDeclaredFields()) {
            if (!f.getName().contains("inventories")) continue;
            try {
                f.setAccessible(true);
                Object val = f.get(pkt);
                if (val instanceof List<?> list) return list;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    /**
     * The account that owns inventory list {@code invIdx}: 1P for bag 0, 2P for bag 1. A single-player session
     * has no 2P user, and the server builds bag 1 from the same 1P account, so fall back to 1P.
     */
    private static LocalShopAccount inventoryOwnerAccount(List<User> users, int invIdx) {
        try {
            if (users.isEmpty()) return null;
            User u = invIdx < users.size() ? users.get(invIdx) : users.get(0);
            if (u == null || u.getAccountKey() == null || u.getAccountKey().isBlank()) return null;
            return LocalShop.INSTANCE.getStore().account(u.getAccountKey());
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Merged equip map (slot -> item id) of every bucket on the account. LocalEquipmentKt builds both S198 bags
     * from {@code equipment[0]}, but merging all buckets keeps a genuinely equipped card from ever being
     * stripped when a profile stores it under the 2P bucket.
     */
    private static java.util.Map<Integer, Integer> equippedSlots(LocalShopAccount acc) {
        java.util.Map<Integer, Integer> merged = new LinkedHashMap<>();
        if (acc == null) return merged;
        try {
            for (java.util.Map<Integer, Integer> bucket : acc.getEquipment().values()) {
                if (bucket != null) merged.putAll(bucket);
            }
        } catch (Throwable ignored) {}
        return merged;
    }

    // ==================== P1-8 Shop Purchase Attribution ====================

    private record ShopAccountSnapshot(int playerIdx, String accountKey, int lucci, Set<Integer> itemIds) {}

    /** Snapshot of the buyer's account taken BEFORE the vanilla C267 handler runs. */
    private static ShopAccountSnapshot snapshotShopAccount(ClientSocket client) {
        try {
            int idx = client.getShopPlayerIndex();
            if (idx < 0 || idx >= client.getUsers().size()) idx = 0;
            User u = client.getUsers().isEmpty() ? null : client.getUsers().get(idx);
            if (u == null) return null;
            String key = u.getAccountKey();
            if (key == null || key.isBlank()) return null;
            LocalShopAccount acc = LocalShop.INSTANCE.getStore().account(key);
            return new ShopAccountSnapshot(
                idx, key, acc.getLucci(), new java.util.LinkedHashSet<>(acc.getItems().keySet()));
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * P1-8: advances quest/progression ONLY when the purchase really changed the buyer's account
     * (gold spent or an item gained), and attributes it to the packet's shopPlayerIndex - previously
     * every purchase was credited to 1P even when 2P bought it, and failed purchases still counted.
     */
    private static void handleShopPurchaseCompleted(ClientSocket client, ShopAccountSnapshot before) {
        if (before == null) {
            ProgressionService.onShopPurchased(client);
            NativeQuestService.onShopPurchased(client);
            return;
        }
        try {
            LocalShopAccount after = LocalShop.INSTANCE.getStore().account(before.accountKey());
            boolean changed = after.getLucci() != before.lucci()
                || !after.getItems().keySet().equals(before.itemIds());
            if (!changed) {
                GmService.log("商城购买未生效，跳过任务/成长推进 account=" + before.accountKey()
                    + " slot=" + before.playerIdx());
                return;
            }
            for (int id : after.getItems().keySet()) {
                if (before.itemIds().contains(id)) continue;
                CharacterRegistry.CharDef card = CharacterRegistry.findByCardItemId(id);
                if (card != null && !card.experimental()) {
                    recordCardPurchase(before.accountKey(), before.playerIdx(), id);
                }
            }
            ProgressionService.onShopPurchased(client, before.playerIdx());
            NativeQuestService.onShopPurchased(client, before.playerIdx());
        } catch (Throwable t) {
            System.err.println("[GM] 商城购买归属处理失败: " + t);
        }
    }

    private static int parsePort(String s, int def) {
        try {
            int p = Integer.parseInt(s.trim());
            return (p >= 1024 && p <= 65535) ? p : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    /**
     * Live mid-match timer update (op 136, magic "GMTM").
     * P1-7: the second field is "milliseconds remaining from NOW" (0 when unlimited), not an absolute limit.
     * CA.exe rebases it on the already elapsed in-match clock so the HUD and the server deadline coincide.
     */
    public static final class GmTimerSyncPkt implements PKT {
        public static final int MAGIC_GMTM = 0x474D544D;
        private final int mode;
        private final int remainingMs;

        public GmTimerSyncPkt(int mode, int remainingMs) {
            this.mode = mode;
            this.remainingMs = remainingMs;
        }

        @Override
        public void encode(SendPacketBase out) {
            out.Encode4(MAGIC_GMTM);
            out.Encode4(mode);
            out.Encode4(remainingMs);
        }
    }

    /** Live mid-match bomber state/mod update (op 136, magic "GMST"). */
    public static final class GmStatSyncPkt implements PKT {
        public static final int MAGIC_GMST = 0x474D5354;
        private final int slotMask;
        private final int cmd;
        private final int arg1;
        private final int arg2;
        private final int arg3;

        public GmStatSyncPkt(int slotMask, int cmd, int arg1, int arg2, int arg3) {
            this.slotMask = slotMask;
            this.cmd = cmd;
            this.arg1 = arg1;
            this.arg2 = arg2;
            this.arg3 = arg3;
        }

        @Override
        public void encode(SendPacketBase out) {
            out.Encode4(MAGIC_GMST);
            out.Encode4(slotMask);
            out.Encode4(cmd);
            out.Encode4(arg1);
            out.Encode4(arg2);
            out.Encode4(arg3);
        }
    }

    /**
     * S->C MonsterDropItem (op 183 / 0xB7, CA.exe 0x005486A9 -> 0x0055FE7A + 0x0055C96F).
     * Spawns a real pickupable item/gold bag on the board at (x, y)!
     */
    public static final class MonsterDropItemPkt implements PKT {
        private final int itemSeq;
        private final int itemType;
        private final int x;
        private final int y;

        public MonsterDropItemPkt(int itemSeq, int itemType, int x, int y) {
            this.itemSeq = itemSeq;
            this.itemType = itemType;
            this.x = x;
            this.y = y;
        }

        @Override
        public void encode(SendPacketBase out) {
            out.Encode2(itemSeq);
            out.Encode1(itemType);
            out.Encode1(x);
            out.Encode1(y);
        }
    }
}
