package bnbemu.server

internal data class KartRaceRule(val checkpoints: Int, val laps: Int)

/** Values copied from the shipped map headers, not menu labels. */
internal object KartRaceRules {
    private val rules: Map<String, KartRaceRule> by lazy {
        checkNotNull(javaClass.getResourceAsStream("/data/kart-race-rules.tsv"))
            .bufferedReader().useLines { lines -> lines.filter { it.isNotBlank() }.associate {
                val fields = it.split('\t')
                fields[0] to KartRaceRule(fields[1].toInt(), fields[2].toInt())
            } }
    }
    fun forMap(name: String?): KartRaceRule? = rules[name]
}

internal class KartRaceProgress {
    private val progress = mutableMapOf<Int, Int>()
    fun reset() = progress.clear()
    /** C129 uses a one-based checkpoint, with zero on the final finish. */
    fun advance(slot: Int, lap: Int, nextCheckpoint: Int, rule: KartRaceRule): Boolean? {
        if (slot !in 0..7 || lap !in 0..rule.laps) return null
        val finished = lap == rule.laps
        if (finished && nextCheckpoint != 0 || !finished && nextCheckpoint !in 1..rule.checkpoints) return null
        val score = lap * rule.checkpoints + if (finished) 0 else nextCheckpoint - 1
        val previous = progress[slot] ?: 0
        if (score != previous + 1 || score > rule.laps * rule.checkpoints) return null
        progress[slot] = score
        return finished
    }
}
