package bnbemu.server

import bnbemu.netty.PKT
import bnbemu.packet.room.*
import java.nio.ByteBuffer

/** Server half of the shipped WriggleScript; native monsters remain client simulated. */
internal class LocalWriggleRound(private val send: (PKT) -> Unit) {
    data class Player(val slot: Int, val team: Int)
    private data class Actor(val id: Int, val owner: Int, val domain: Int, val type: Int,
                             var created: Boolean = false, var trapped: Boolean = false, var dead: Boolean = false)
    private val actors = mutableMapOf<Int, Actor>()
    private val reusableAt = mutableMapOf<Int, Long>()
    private val respawns = mutableListOf<Pair<Long, Int>>()
    private var players = emptyList<Player>()
    private var teams = emptyList<Int>()
    private val scores = IntArray(2)
    private val kills = IntArray(2)
    private var nextId = 0
    private var startedAt: Long? = null
    private var initialSpawned = false
    private var ended = false
    val active get() = startedAt != null && !ended
    val timeLimitMs get() = 90_000L
    private val owner get() = players.first().slot
    private val perSide get() = if (players.size > 2) 6 else 4
    private val sendThreshold get() = if (players.size > 2) 7 else 4

    fun begin(roster: List<Player>, nowMs: Long): Boolean {
        if (startedAt != null || roster.isEmpty()) return false
        players = roster.sortedBy { it.slot }
        teams = players.map { it.team }.distinct().take(2)
        startedAt = nowMs
        repeat(2) { send(WriggleScore(it, 0)) }
        return true
    }

    /** Returns winning room slot, or -1 for a tie, exactly once at the script's 90 seconds. */
    fun tick(nowMs: Long): Int? {
        val start = startedAt ?: return null
        if (ended) return null
        if (nowMs - start >= timeLimitMs) {
            ended = true
            val winningDomain = when { scores[0] > scores[1] -> 0; scores[1] > scores[0] -> 1; else -> return -1 }
            return players.firstOrNull { it.team == teams.getOrNull(winningDomain) }?.slot ?: -1
        }
        if (!initialSpawned && nowMs - start >= 2000) {
            initialSpawned = true
            repeat(2) { domain ->
                val first = nextId
                repeat(perSide) {
                    actors[nextId] = Actor(nextId, owner, domain, 16)
                    nextId++
                }
                send(WriggleSpawn(0, owner, first, domain, perSide, (first * 37 + nowMs.toInt()) and 255))
            }
        }
        val due = respawns.filter { it.first <= nowMs }
        respawns.removeAll(due.toSet())
        due.forEach { spawn(it.second, 16, nowMs) }
        return null
    }

    private fun spawn(domain: Int, type: Int, nowMs: Long): Boolean {
        val id = (0 until 120).map { (nextId + it) % 120 }.firstOrNull {
            actors[it]?.dead != false && (reusableAt[it] ?: 0) <= nowMs
        } ?: return false
        nextId = (id + 1) % 120
        actors[id] = Actor(id, owner, domain, type)
        send(WriggleSpawn(if (type == 16) 0 else 2, owner, id, domain, 1, (id * 37 + nowMs.toInt()) and 255))
        return true
    }

    fun position(senderSlots: Set<Int>, slot: Int, id: Int, x: Int, y: Int) {
        val actor = actors[id] ?: return
        if (!active || slot != actor.owner || slot !in senderSlots || actor.dead ||
            x !in 0..640 || y !in 0..600) return
        send(WrigglePosition(id, x, y))
    }

    fun spawned(senderSlots: Set<Int>, slot: Int, id: Int, success: Int) {
        val actor = actors[id] ?: return
        if (!active || slot != actor.owner || slot !in senderSlots || actor.dead || success !in 0..1) return
        if (actor.created) send(WriggleSpawned(slot, id))
    }

    fun create(senderSlots: Set<Int>, type: Int, encoded: ByteArray): Boolean {
        if (!active || type !in 16..18 || encoded.size != 24) return false
        // C136 EncodeBuffer encrypts each LE dword as BE xor 96CA5395.
        val packed = ByteBuffer.wrap(encoded, 8, 4).int xor 0x96CA5395.toInt()
        val id = packed and 65535
        val slot = packed ushr 16
        val actor = actors[id] ?: return false
        val scriptClass = ByteBuffer.wrap(encoded, 16, 4).int xor 0x96CA5395.toInt()
        if (actor.owner != slot || slot !in senderSlots || actor.type != type || actor.dead ||
            scriptClass != if (type == 16) 100 else if (type == 17) 300 else 400) return false
        if (!actor.created) {
            actor.created = true
            send(MonsterCreate(id, slot, type, encoded))
        }
        return true
    }

    fun state(senderSlots: Set<Int>, id: Int, command: Int, payload: ByteArray, hitSlot: Int?, nowMs: Long) {
        val actor = actors[id] ?: return
        if (!active || !actor.created || actor.dead) return
        if (command == 11) {
            // C161 hit command has no matching native receive case: transform it
            // into native death action 3, never echo unsupported action 11.
            val source = players.firstOrNull { it.slot == hitSlot && it.slot in senderSlots } ?: return
            if (!actor.trapped) return
            retire(actor, nowMs)
            val domain = teams.indexOf(source.team)
            if (domain !in 0..1) return
            if (actor.type == 16) {
                respawns.add(nowMs + 2000 to actor.domain)
                kills[domain]++
                if (kills[domain] % sendThreshold == 0 && spawn(1 - domain, 17, nowMs)) {
                    scores[domain]++
                    send(WriggleScore(domain, scores[domain]))
                }
            }
            return
        }
        if (actor.owner !in senderSlots) return
        when (command) {
            0 -> if (payload.size in 2..1026) send(WriggleState(id, 0, payload))
            2 -> if (payload.isEmpty() && !actor.trapped) {
                actor.trapped = true; send(WriggleState(id, 2))
            }
            3 -> if (payload.isEmpty()) {
                retire(actor, nowMs)
                if (actor.type == 16) respawns.add(nowMs + 2000 to actor.domain)
            }
            1 -> if (payload.size == 1) send(WriggleState(id, command, payload))
            5, 6, 7 -> if (payload.size == 4) send(WriggleState(id, command, payload))
            8 -> if (payload.size == 2) send(WriggleState(id, command, payload))
            9, 10 -> if (payload.isEmpty()) send(WriggleState(id, command))
        }
    }

    private fun retire(actor: Actor, nowMs: Long) {
        actor.dead = true
        reusableAt[actor.id] = nowMs + 4000
        send(WriggleState(actor.id, 3))
    }

    fun score(domain: Int) = scores[domain]
}
