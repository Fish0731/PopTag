package bnbemu.packet.room

import bnbemu.netty.PKT

// S→C BattleItemThrowDrop (EN op 173 / 0xAD, CA.exe 0x0055A7BD -> 0x00548130 -> 0x0055C96F)
// 激战模式 NPC 死亡时物品从死亡点以 70px 抛物线四散飞向目标格:
//   Encode1(type)       -- 道具类型 ID
//   Encode2(sequence)   -- 地图道具动态序号 (600..999)
//   Encode4(srcPixelX)  -- 起点像素 X (= deathCol * 40)
//   Encode4(srcPixelY)  -- 起点像素 Y (= deathRow * 40 + 39)
//   Encode1(row)        -- 落点行 (0..height-1)
//   Encode1(col)        -- 落点列 (0..width-1)
// CA.exe 0x00548196 先调用 0x0056133D 校验落点无墙体/箱子/炸弹/占位后，经 0x004712DA 设定 15 帧抛物线飞行轨迹。
fun BattleItemThrowDrop(
    type: Int,
    sequence: Int,
    srcPixelX: Int,
    srcPixelY: Int,
    row: Int,
    col: Int
) = PKT {
    Encode1(type)
    Encode2(sequence)
    Encode4(srcPixelX)
    Encode4(srcPixelY)
    Encode1(row)
    Encode1(col)
}
