package bnbemu.packet.room

import bnbemu.netty.PKT

/**
 * S→C op 140: CancelBomberEvent (CA.exe 0x0054A596).
 *
 * Cancels an unconfirmed pending manual bomb on the client:
 * - Looks up the board for [subType] (context 0..3 via 0x005482C8)
 * - Removes the pending bomb matching [bombToken] from [slot]'s CBombBag (0x00533E13 -> 0x0044BD13)
 * - Decrements `CGameStage+0x3050[slot]` (`m_pendingBombs[slot]--`), preventing permanent bomb-cap drift.
 */
fun CancelBomberEvent(
    subType: Int,
    slot: Int,
    bombToken: Int
) = PKT {
    Encode2(subType)
    Encode2(slot)
    Encode4(bombToken)
}
