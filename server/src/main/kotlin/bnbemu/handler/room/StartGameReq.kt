package bnbemu.handler.room

import bnbemu.data.FxdynMapInfo
import bnbemu.data.FxdynRecord
import bnbemu.data.playerBattleOnly
import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.Decode4
import bnbemu.netty.PKTHandler
import bnbemu.packet.PracticeAiLevel
import bnbemu.packet.PracticeBoard
import bnbemu.packet.PracticeStartInfo
import bnbemu.packet.PRACTICE_TIME_UNLIMITED_SEC
import bnbemu.packet.room.GameStartMapInfo
import bnbemu.packet.room.StartGameResult
import bnbemu.server.RANDOM_BOMBER
import bnbemu.server.Room
import bnbemu.server.bomber
import bnbemu.server.color
import kotlin.random.Random

// ============================================================================
// 地图表: 与 S→C op 210 共用唯一事实源 data/FxdynMapInfo.records
// ============================================================================
// 客户端 CDynamicMapMan 只把 flag==0 的记录按数组顺序装入选图数组，其 0-based 下标
// 就是 C→S op 85 / op 92 的 mapId；themeId 等于记录的 sort_order。
// op 210 的下发包体由同一 List<FxdynRecord> 序列化，因此改 JSON 时下发内容与
// mapId 编号必然同步，不会再出现「表已更新、编号没跟上」的漂移。
// 依据: CA.exe 0x52F56C / 0x51C60F / 0x531A09，详见 docs/client/ssd-file.md (3)(5)。
data class MapInfo(val name: String, val themeId: Int, val playerBattleOnly: Boolean = false) {
    fun allowedIn(gameMode: Int): Boolean = !playerBattleOnly || gameMode == 0
}

private const val FALLBACK_MAP_NAME = "Cemetery03"

val mapIdTable: Map<Int, MapInfo> by lazy { loadMapIdTable() }

// FxdynMapInfo 读取/校验失败一律 fail-fast，这里只对结果做完整性检查。
fun loadMapIdTable(): Map<Int, MapInfo> = loadMapIdTable(FxdynMapInfo.gameRecords)

internal fun loadMapIdTable(records: List<FxdynRecord>): Map<Int, MapInfo> {
    val table = LinkedHashMap<Int, MapInfo>()
    records.filter { it.flag == 0 }.forEachIndexed { mapId, r ->
        table[mapId] = MapInfo(r.name, r.sortOrder, r.playerBattleOnly)
    }
    check(table.isNotEmpty()) { "fxdynmapinfo.json 中没有 flag==0 的记录" }
    return table
}

// ============================================================================
// C→S op 92: 開始遊戲請求 (StartGameReq) — 房間/練習房內點擊"開始"後發出
// ============================================================================
// 逆向確認:
//   CA.exe 0x00528071 (CPrepareStrategyAIBattle::OnButtonClick / 房間開始序列).
//   客戶端在 0x00528076 構造 CSendPacket(0x5C = 92), 並於 0x00531A09 寫入欄位:
//     Encode4: mapId 地圖 ID
//     Encode2: themeId 地图主题 ID
//     Encode1: subtype 子模式 固定0
//     Encode4: roomSelectedMapId (房间界面原始选项 ID：取自 CDynamicMapMan[+0x40]，若房间选的是具体地图，此值与参数 1 mapId 相同。若房间选的是“随机地图”，则此处为该虚拟按钮 ID)
//     Encode1: isCustomMap （0 = 官方内置预置地图；1 = 自定义/外部下载地图）
//     Encode1: fileCheckType （地图文件完整性校验标志。1 = 跳过文件哈希校验（官方内置地图或随机地图）0 = 需比对文件哈希，此时封包体会在后面紧跟一个 Encode4(mapFileCrc32) 传入该地图文件的 CRC32 防作弊。）
//     Encode4: eventParam （活动 / 赛事参数）
//   (17B body, tst.pcap stream4 sq=91).
//   在舊版 TW_5 / CN_12 協議中對應 StartGameReq (TW_5 op 106).
// 伺服器回覆對局啟動序列:
//   [111 PracticeAiLevel, 112 GameStartMapInfo, 100 PracticeStartInfo, 136 PracticeBoard].
// 之後客戶端完成加載發送 149 Ready Ack, 伺服器啟動對局主循環 (Room.startGame).
val StartGameReq = PKTHandler { c ->
    val request = decodeLocalStartRequest() ?: return@PKTHandler
    if (Room.localGameMode == 14 &&
        mapIdTable[Room.mapId]?.name?.startsWith("MonUnlimited") == true
    ) {
        // The chooser holds a virtual random map entry. The server selection
        // resolves that entry to a concrete campaign board before starting.
        launchLocalMatch(c, Room.mapId, Room.themeId)
        return@PKTHandler
    }

    if (request.mapId != Room.mapId || request.themeId != Room.themeId) {
        println("mapId or themeId mismatch")
        if (request.mapId in mapIdTable) {
            Room.mapId = request.mapId
            Room.themeId = request.themeId
        }
    }

    launchLocalMatch(c, request.mapId, request.themeId)
}

/** Start a board through the normal prepare-stage handshake. */
fun launchLocalMatch(c: bnbemu.netty.ClientSocket, mapId: Int, themeId: Int, replenish: Boolean = true) {
    if (!bnbemu.server.Lobby.checkMultiplayerStartAllowed(c, replenish)) return
    if (mapIdTable[mapId]?.allowedIn(Room.localGameMode) == false) {
        c.send(StartGameResult(2))
        return
    }
    // A user-started raid always begins at part one, including after reconnect
    // from a room whose old selected map was an intermediate stage.
    if (Room.localGameMode == 14 && replenish) {
        val name = mapIdTable[mapId]?.name.orEmpty()
        val parts = Regex("(MonPen|Monster|MonSeal|MonTurtle|MonRobot)([0-9]+)").matchEntire(name)
        val first = when {
            name.startsWith("MonUnlimited") -> "MonUnlimited01"
            parts != null -> {
                val number = parts.groupValues[2].toInt()
                parts.groupValues[1] + (number - (number - 1) % 3).toString().padStart(2, '0')
            }
            else -> name
        }
        val entry = mapIdTable.entries.firstOrNull { it.value.name == first }
        if (entry != null && entry.key != mapId) {
            Room.mapId = entry.key; Room.themeId = entry.value.themeId
            launchLocalMatch(c, entry.key, entry.value.themeId, replenish = true)
            return
        }
    }
    val mapName = mapIdTable[mapId]?.name ?: FALLBACK_MAP_NAME
    println("StartGame. mapId: $mapId, mapName: $mapName")

    // 開局名冊 = 房間裡真正參戰的槽位 (op 89 踢掉的 AI 已被清成 user=null / isAI=false)。
    // 與 Room.resetMatchState 的 hasSeat() 判據必須完全一致, 否則會出現
    // 「服務端按 6 個 AI 判勝負、客戶端卻照 op112 的 8 槽名冊生成 7 個 AI」的錯位。
    // 異常防護: 若房間槽位尚未初始化 (例如非練習房流程), 退回舊的 8 槽名冊,
    // 避免給客戶端發 slotCount=0 導致對局載入失敗。
    val limit = localMapSeatLimit(mapId)
    fitLocalMapNpcSeats(mapId)
    val activeSlots = Room.slots.indices.filter { i -> Room.slots[i].user != null || Room.slots[i].isAI }
        .ifEmpty { (0 until limit).toList() }
    if (activeSlots.size > limit) {
        c.send(StartGameResult(3))
        return
    }
    println("StartGame. activeSlots=$activeSlots (AI=${activeSlots.count { Room.slots[it].isAI }})")

    if (replenish) c.users.firstOrNull()?.let { user ->
        bnbemu.server.needleStockPackets(c.users.size).forEach { c send it }   // 先建持有物, op198 热键穿戴的前置
        c send bnbemu.server.localUserInventory(user, practice = true, inGame = true)
    }
    val defaultSpawns = intArrayOf(2, 1, 6, 0, 3, 4, 5, 7)
    val spawnPositions = defaultSpawns.copyOf()
    if (limit < defaultSpawns.size) {
        val usable = defaultSpawns.filter { it < limit }
        activeSlots.forEachIndexed { index, slot -> spawnPositions[slot] = usable[index] }
    }
    if (mapName.matches(Regex("Wriggle0[1-5]"))) {
        // Native Wriggle maps have four births: indices 0/1 are the left
        // domain, 2/3 the right. CWriggleComponent divides spawn index by 2.
        val teams = activeSlots.map { Room.slots[it].color.toInt() }.distinct()
        if (teams.size != 2 || teams.any { team -> activeSlots.count { Room.slots[it].color.toInt() == team } > 2 }) {
            c.send(StartGameResult(3)); return
        }
        teams.forEachIndexed { domain, team ->
            activeSlots.filter { Room.slots[it].color.toInt() == team }.forEachIndexed { index, slot ->
                spawnPositions[slot] = domain * 2 + index
            }
        }
    }
    if (replenish) {
        Room.matchBombers = activeSlots.filter { Room.slots[it].bomber.toInt() == RANDOM_BOMBER }
            .associateWith { Random.nextInt(8) }
    }
    val initiatorSlots = Room.slots.indices.filter { Room.slots[it].user?.c === c }
    val primarySlot = initiatorSlots.firstOrNull() ?: 0
    val primaryUser = Room.slots.getOrNull(primarySlot)?.user ?: c.users.firstOrNull()
    bnbemu.server.Lobby.broadcastMatchStart(
        c,
        replenish,
        mapName,
        PracticeAiLevel(),
        GameStartMapInfo(
            randomSeed = Random.nextInt(0x7FFFFFFF),
            mapId = mapId,
            themeId = themeId,
            mapName = mapName,
            gameOptions = Room.localGameMode,
            activeSlots = activeSlots,
            spawnPositions = spawnPositions,
            resolvedBombers = Room.matchBombers,
            timeLimitSec = 0,
            useSelectedColors = Room.localGameMode == 15,
        ),
        PracticeStartInfo(bombStyle = bnbemu.server.localBombStyle(primaryUser), user = primaryUser, slot = primarySlot),
    )
    if (bnbemu.server.Lobby.uniqueHumanClientCount() <= 1) {
        if (initiatorSlots.size > 1) {
            initiatorSlots.drop(1).forEach { extraSlot ->
                val extraUser = Room.slots[extraSlot].user ?: return@forEach
                c send PracticeStartInfo(bombStyle = bnbemu.server.localBombStyle(extraUser), user = extraUser, slot = extraSlot)
            }
        } else if (initiatorSlots.isEmpty()) {
            c.users.getOrNull(1)?.let { second ->
                c send PracticeStartInfo(bombStyle = bnbemu.server.localBombStyle(second), user = second, slot = 1)
            }
        }
        c.send(
            // Keep the stage-clear clock and server deadline on the same time limit.
            PracticeBoard(timeLimitSec = when (Room.localGameMode) {
                14 -> bnbemu.packet.MONSTER_TIME_LIMIT_SEC
                15 -> 0
                16 -> bnbemu.packet.AI_BATTLE_TIME_LIMIT_SEC
                else -> if (bnbemu.server.isZombieSeedMap(mapName)) bnbemu.packet.ZOMBIE_TIME_LIMIT_SEC else null
            }),
        )
    }

    // 啟動對局主循環 (onTick: 水泡倒计时与 op 138 爆炸状态同步)
    Room.startGame(loadedMapId = mapId)
}
