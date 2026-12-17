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
        if (slot in 4..7 && isDroppableType(type)) upgrades.getOrPut(slot) { mutableListOf() }.add(type)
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
    @Synchronized fun death(slot: Int): List<Drop> {
        val collected = upgrades.remove(slot) ?: return emptyList()
        if (collected.isEmpty()) return emptyList()
        // Native CItemMan accepts dynamically assigned entries 600..999;
        // map-created entries below 600 retain their original identities.
        // Drop all non-Ctrl pickups collected by this NPC so they can be scattered across the map.
        val available = (600..999).filter { it !in dynamic }.take(collected.size)
        return available.mapIndexed { index, sequence ->
            dynamic.add(sequence); consumed.remove(sequence)
            Drop(sequence, collected[index])
        }
    }
    companion object {
        /**
         * Returns true for passive stat upgrades and buffs/debuffs from `Attr/ItemAttr`
         * (`f[1] == 0 && f[2] == 1`) that an NPC can eat and drop upon death in Battle Mode.
         * Explicitly excludes:
         * - Mount / ride consumables (`f[2] == 2`: types 25..37, e.g. Airship, Owl, Turtle, Kart, Tank, Larva)
         * - Ctrl-usable active items (`f[1] > 0`: types 79..91, 93..133)
         * - Lucci/Exp/Treasure/Event/Reward/Special mode tokens.
         */
        fun isDroppableType(type: Int): Boolean =
            type in 0..11 || type == 76 || type == 77 || type == 78 || type == 92
    }
}
