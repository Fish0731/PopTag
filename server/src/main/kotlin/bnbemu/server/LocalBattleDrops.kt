package bnbemu.server

/** Per-board ledger of upgrades actually collected by battle NPCs. No shop stock. */
internal class LocalBattleDrops {
    private val upgrades = mutableMapOf<Int, MutableList<Int>>()
    private val consumed = mutableSetOf<Int>()
    private val dynamic = mutableSetOf<Int>()
    @Synchronized fun reset() { upgrades.clear(); consumed.clear(); dynamic.clear() }
    @Synchronized fun picked(slot: Int, sequence: Int, type: Int) {
        dynamic.remove(sequence)
        if (!consumed.add(sequence)) return
        // Record standard ground stat/ability upgrades (0=bubble, 1=skate, 2=potion,
        // 5=max potion from airplane, 3/4/6/7=other battle upgrades); ignore gold (25/41/76) & special items.
        if (slot in 4..7 && type in 0..7) upgrades.getOrPut(slot) { mutableListOf() }.add(type)
    }
    data class Drop(val sequence: Int, val type: Int)
    @Synchronized fun allocate(types: List<Int>): List<Drop>? {
        val available = (600..999).filter { it !in dynamic }.take(types.size)
        if (available.size != types.size) return null
        return types.mapIndexed { index, type ->
            val sequence = available[index]
            dynamic.add(sequence); consumed.remove(sequence)
            Drop(sequence, type)
        }
    }
    @Synchronized fun death(slot: Int): Drop? {
        val collected = upgrades.remove(slot) ?: return null
        if (collected.isEmpty()) return null
        // Native CItemMan accepts dynamically assigned entries 600..999;
        // map-created entries below 600 retain their original identities.
        // Return one of the NPC's own pickups, not its starting abilities.
        return allocate(listOf(collected.last()))?.single()
    }
}
