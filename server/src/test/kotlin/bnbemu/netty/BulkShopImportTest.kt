package bnbemu.netty

import bnbemu.packet.ItemDef
import bnbemu.packet.ShopCatalog
import bnbemu.packet.encodeAvatarDefinitions
import io.netty.buffer.Unpooled
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class BulkShopImportTest {
    @Test fun fullNationalBatchSurvivesCatalogEncodingWithGoldPricesAndOriginalNames() {
        val imports=requireNotNull(javaClass.getResourceAsStream("/data/shop-import-20261116.tsv"))
            .bufferedReader().useLines { lines -> lines.filterNot { it.startsWith("#") || it.isBlank() }.map { it.split('\t') }.toList() }
        assertEquals(2607,imports.size,"This batch is a retained publication baseline, not a cap on future imports")
        val definitionBlock=ItemDef.buildBlock(ItemDef.DEFAULT_ITEMS)
        val definitions=ItemDef.decodeBlock(definitionBlock).associateBy { it.itemId }
        val catalogBlock=ShopCatalog.buildBlock(ShopCatalog.DEFAULT_ITEMS)
        val catalog=ShopCatalog.decodeBlock(catalogBlock)
        assertTrue(definitionBlock.size>65536)
        assertTrue(catalogBlock.size>65536)
        assertEquals(catalog.size,catalog.map { it.prodId }.toSet().size)
        val products=catalog.groupBy { it.itemId }
        for(row in imports) {
            val id=row[0].toInt();val category=row[1].toInt();val name=row[3]
            assertEquals(category,requireNotNull(definitions[id]).category)
            val product=requireNotNull(products[id]) { "Missing imported product $name ($id)" }.single()
            assertEquals(category,product.category)
            assertEquals(name,product.name)
            assertEquals(1,product.count)
            assertEquals(1,product.tail.f9)
            assertTrue(product.tail.price1 in 120000..880000,"$name must keep normal consumable gold pricing")
        }
    }

    @Test fun existingClientCosmeticsKeepTheirCharacterAndGoldPrice() {
        val definitions = ItemDef.DEFAULT_ITEMS.filter { it.itemId in 986_000_000 until 987_000_000 }
        val catalog = ShopCatalog.DEFAULT_ITEMS.associateBy { it.itemId }
        assertEquals(mapOf(3 to 40, 14 to 20, 19 to 115), definitions.groupingBy { it.category }.eachCount())
        assertEquals(setOf(1, 2, 3, 4, 7), definitions.filter { it.category == 3 }.map { it.skinId }.toSet())
        val avatars = definitions.filter { it.category == 19 }
        assertEquals(setOf(8, 9, 10, 11), avatars.map { it.skinId }.toSet())
        assertEquals(setOf(1, 10), avatars.map { it.targetCharId }.toSet())
        for (definition in definitions) {
            val product = requireNotNull(catalog[definition.itemId]) { "Missing product ${definition.itemId}" }
            assertEquals(definition.desc, product.name)
            if (definition.category in setOf(3, 19)) assertFalse(product.name.matches(Regex(".+·.+ [0-9]+")))
            assertEquals(definition.category, product.category)
            assertEquals(1, product.count)
            assertEquals(1, product.tail.f9)
            assertTrue(product.tail.price1 > 0)
        }
        assertEquals("游乐场", catalog.getValue(710213).name)
        assertEquals("蓝调节奏", catalog.getValue(2274).name)
        assertEquals("白云效果", catalog.getValue(2444).name)
        val payload = Unpooled.buffer()
        try {
            SendPacketBase(payload, 3).encodeAvatarDefinitions(avatars)
            assertEquals(avatars.size, payload.Decode1)
            for (avatar in avatars) {
                assertEquals(avatar.skinId, payload.Decode4)
                assertEquals(avatar.targetCharId, payload.Decode4)
                assertEquals(avatar.param, payload.Decode4)
            }
            assertFalse(payload.isReadable)
        } finally {
            payload.release()
        }
    }
}
