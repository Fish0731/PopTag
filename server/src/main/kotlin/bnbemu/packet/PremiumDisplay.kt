package bnbemu.packet

import bnbemu.netty.SendPacketBase

/** Native CStockContainer::ReadPremiumDisplay (66FE1E), shared by S17/S227.
 * Entries refer to shop product IDs; CSlotViewerStrategyPremium resolves these
 * against owned item stock before drawing. The icon key is Item/<iconSuffix>.
 * This is not a list of logged-in players or an equipment update.
 */
internal data class PremiumDisplayEntry(val slot: Int, val productId: Int, val iconSuffix: String)

internal fun premiumDisplayEntries(): List<PremiumDisplayEntry> = listOf(
    // Native premium cells draw at their top-left; the gameplay sprite is foot-anchored.
    PremiumDisplayEntry(5, ShopCatalog.DEFAULT_ITEMS.single { it.itemId == 10023 }.prodId, "AdvMotionBlurPremium")
)

internal fun SendPacketBase.encodePremiumDisplay() {
    val entries = premiumDisplayEntries()
    require(entries.map { it.slot }.distinct().size == entries.size && entries.all { it.slot in 0..11 })
    Encode4(entries.size)
    for (entry in entries) {
        Encode1(entry.slot)
        Encode4(entry.productId)
        EncodeCipherStr(entry.iconSuffix)
    }
}
