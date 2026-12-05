package bnbemu.netty

import bnbemu.packet.*
import io.netty.buffer.Unpooled
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PremiumDisplayTest {
    private fun checkTail(body: io.netty.buffer.ByteBuf) {
        assertEquals(1, body.Decode4)
        assertEquals(5, body.Decode1)
        val product = ShopCatalog.DEFAULT_ITEMS.single { it.itemId == 10023 }
        assertEquals(product.prodId, body.Decode4)
        val icon = ByteArray(body.Decode2).also { body.readBytes(it) }
        assertArrayEquals(encodeName("AdvMotionBlurPremium"), icon)
        assertEquals(0, body.readableBytes())
        // Product lookup in native 665453 must resolve a stock entry, not an
        // account/user ID. That stock in turn points at the purchased item.
        assertEquals(20, product.category)
        assertEquals("Item/AdvMotionBlur", ItemDef.DEFAULT_ITEMS.single { it.itemId == product.itemId }.name)
    }

    @Test fun profileTailIsPremiumProductDisplayRatherThanPlayerIdentities() {
        val body = Unpooled.buffer()
        try {
            MyPageInfo(session = byteArrayOf()).encode(SendPacketBase(body, 3))
            assertEquals(1, body.Decode1)
            repeat(3) { body.Decode4 }
            assertEquals(0, body.Decode2)
            assertEquals(0, body.Decode1)
            checkTail(body)
        } finally { body.release() }
    }

    @Test fun shopEntryKeepsTheSamePremiumDisplayInsteadOfClearingIt() {
        val body = Unpooled.buffer()
        try {
            EnterShopStage().encode(SendPacketBase(body, 3))
            repeat(2) { assertEquals(0, body.Decode1) }
            repeat(6) { body.Decode4 }
            assertEquals(0, body.Decode2)
            checkTail(body)
        } finally { body.release() }
    }
}
