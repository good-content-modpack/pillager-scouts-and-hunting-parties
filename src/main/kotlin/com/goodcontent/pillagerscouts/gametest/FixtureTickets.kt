package com.goodcontent.pillagerscouts.gametest

import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.TicketType
import net.minecraft.world.level.ChunkPos
import java.util.WeakHashMap

/** Server-thread only. A dedicated type keeps cleanup independent of vanilla forced chunks. */
internal class FixtureTickets(name: String, private val radius: Int) {
    private val ticket = TicketType.create(name, compareBy<ChunkPos>({ it.x }, { it.z }))
    private val held = WeakHashMap<ServerLevel, MutableSet<ChunkPos>>()

    fun hold(level: ServerLevel, pos: ChunkPos) {
        level.chunkSource.addRegionTicket(ticket, pos, radius, pos)
        held.getOrPut(level) { mutableSetOf() }.add(pos)
    }

    fun release(level: ServerLevel, pos: ChunkPos) {
        val owned = held[level] ?: return
        if (pos !in owned) return
        level.chunkSource.removeRegionTicket(ticket, pos, radius, pos)
        owned.remove(pos)
        if (owned.isEmpty()) held.remove(level)
    }

    fun releaseAll(level: ServerLevel) {
        held[level]?.toList()?.forEach { release(level, it) }
    }
}
