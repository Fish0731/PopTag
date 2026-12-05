package bnbemu.server
import kotlin.random.Random

internal fun isZombieSeedMap(name: String?): Boolean =
    name != null && name.length == 8 && name.startsWith("Zombie0") && name.last() in '1'..'6'

internal fun chooseZombieSeed(slots: Iterable<Int>, random: Random = Random.Default): Int? {
    val players = slots.filter { it in 0..7 }.distinct()
    return if (players.size < 2) null else players.random(random)
}
