package bnbemu.server

/** Conservative empty floor cells exported from the shipped zombie boards. */
internal object ZombieMedicineCells {
    data class Cell(val x: Int, val y: Int)
    private val boards: Map<String, List<Cell>> by lazy {
        checkNotNull(javaClass.getResourceAsStream("/data/zombie-medicine-cells.tsv"))
            .bufferedReader().useLines { lines -> lines.filter { it.isNotBlank() }.associate { line ->
                val (name, cells) = line.split('\t')
                name to cells.split(';').map { cell ->
                    val (x, y) = cell.split(',').map(String::toInt)
                    Cell(x, y)
                }
            } }
    }
    fun forMap(name: String) = boards[name].orEmpty()
    fun choose(name: String, x: Int, y: Int, occupied: Set<Cell> = emptySet()): Cell? {
        val cells = forMap(name).filterNot { it in occupied }
        return cells.firstOrNull { it.x == x && it.y == y } ?: cells.randomOrNull()
    }
}
