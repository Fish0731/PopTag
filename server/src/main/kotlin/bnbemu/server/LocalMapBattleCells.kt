package bnbemu.server

import java.util.Collections
import java.util.concurrent.ThreadLocalRandom

data class BattleCell(val x: Int, val y: Int)

internal data class BattleBoardLayout(
    val openCells: List<BattleCell>,
    val boxCells: Set<BattleCell>
)

internal object LocalMapBattleCells {
    private val boards: Map<String, BattleBoardLayout> by lazy {
        val stream = javaClass.getResourceAsStream("/data/local-map-battle-cells.tsv") ?: return@lazy emptyMap()
        stream.bufferedReader().useLines { lines ->
            lines.filter { it.isNotBlank() }.associate { line ->
                val fields = line.split('\t')
                val open = parseCells(fields.getOrElse(1) { "" })
                val boxes = parseCells(fields.getOrElse(2) { "" }).toSet()
                fields[0] to BattleBoardLayout(open, boxes)
            }
        }
    }

    private fun parseCells(raw: String): List<BattleCell> {
        if (raw.isBlank()) return emptyList()
        return raw.split(';').mapNotNull { token ->
            val parts = token.split(',')
            if (parts.size != 2) return@mapNotNull null
            val x = parts[0].toIntOrNull() ?: return@mapNotNull null
            val y = parts[1].toIntOrNull() ?: return@mapNotNull null
            BattleCell(x, y)
        }
    }

    fun forBoard(name: String): BattleBoardLayout? = boards[name]

    fun selectScatterCells(
        boardName: String?,
        bounds: LocalMapBounds,
        count: Int,
        brokenBoxCells: Set<BattleCell> = emptySet(),
        occupiedItemCells: Set<BattleCell> = emptySet(),
        rng: java.util.Random = ThreadLocalRandom.current()
    ): List<BattleCell> {
        if (count <= 0) return emptyList()
        val layout = boardName?.let(::forBoard)
        val walkable = buildList {
            if (layout != null) {
                addAll(layout.openCells.filter { bounds.contains(it.x, it.y) })
                addAll(brokenBoxCells.filter { it in layout.boxCells && bounds.contains(it.x, it.y) })
            }
        }.distinct().ifEmpty {
            buildList {
                for (y in 0 until bounds.height) {
                    for (x in 0 until bounds.width) {
                        add(BattleCell(x, y))
                    }
                }
            }
        }
        if (walkable.isEmpty()) return emptyList()

        val free = walkable.filter { it !in occupiedItemCells }.toMutableList()
        Collections.shuffle(free, rng)
        if (free.size >= count) return free.take(count)

        val chosen = ArrayList<BattleCell>(count)
        chosen.addAll(free)
        val freeSet = free.toSet()
        val fallback = walkable.filter { it !in freeSet }.toMutableList()
        Collections.shuffle(fallback, rng)
        chosen.addAll(fallback.take(count - chosen.size))

        if (chosen.size < count) {
            val pool = walkable.toMutableList()
            while (chosen.size < count) {
                Collections.shuffle(pool, rng)
                val need = count - chosen.size
                chosen.addAll(pool.take(need))
            }
        }
        return chosen
    }
}
