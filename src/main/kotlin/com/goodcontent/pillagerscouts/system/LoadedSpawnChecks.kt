package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagercampaigns.core.VirtualReachability
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.phys.AABB
import kotlin.math.abs

/** Live checks and packet placement only. This never proposes a campaign route. */
internal object LoadedSpawnChecks {
    private const val PACKET_RADIUS = 5
    private val cardinal = listOf(1 to 0, 0 to 1, -1 to 0, 0 to -1)

    fun isNearSurface(player: ServerPlayer): Boolean {
        val chunk = player.serverLevel().chunkSource.getChunkNow(player.blockX shr 4, player.blockZ shr 4) ?: return false
        val surfaceY = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, player.blockX and 15, player.blockZ and 15) + 1
        return player.blockY >= surfaceY - 8
    }

    // Preflight the same packet we will insert. A generic two-block site can permanently
    // strand a committed assault under a canopy. Never reserve positions between checks.
    fun packetPositions(level: ServerLevel, anchor: BlockPos, types: List<EntityType<*>>): List<BlockPos> {
        val occupied = mutableListOf<AABB>()
        return memberPositions(level, anchor, types.size) { i, pos ->
            val box = types[i].dimensions.makeBoundingBox(pos.x + 0.5, pos.y.toDouble(), pos.z + 0.5)
            if (occupied.any { it.intersects(box) } || !level.isPositionEntityTicking(pos) ||
                !level.worldBorder.isWithinBounds(box) || !level.noCollision(box) || level.containsAnyLiquid(box) ||
                level.getEntitiesOfClass(LivingEntity::class.java, box).isNotEmpty()) false
            else { occupied += box; true }
        }
    }

    fun memberPositions(level: ServerLevel, anchor: BlockPos, count: Int,
                        fits: (Int, BlockPos) -> Boolean = { _, _ -> true }): List<BlockPos> {
        val terrain = VirtualCampaignTerrain(level, 0)
        fun BlockPos.point() = VirtualReachability.Point(x, y, z)
        if (terrain.spawnCell(anchor.point()) != VirtualReachability.Cell.CLEAR) return emptyList()
        val local = VirtualReachability(anchor.point(), VirtualReachability.Bounds(
            anchor.x - PACKET_RADIUS..anchor.x + PACKET_RADIUS, level.minBuildHeight..level.maxBuildHeight - 1,
            anchor.z - PACKET_RADIUS..anchor.z + PACKET_RADIUS), { false }, { 0 }, 1, terrain::cell)
        val queue = java.util.ArrayDeque<BlockPos>()
        val seen = hashSetOf(anchor.x to anchor.z)
        val positions = mutableListOf<BlockPos>()
        queue += anchor
        while (queue.isNotEmpty() && positions.size < count) {
            val current = queue.removeFirst()
            // A recruit can walk through tall grass, but may not materialize inside it.
            if (terrain.spawnCell(current.point()) == VirtualReachability.Cell.CLEAR && fits(positions.size, current))
                positions += current
            cardinal.forEach { (dx, dz) ->
                val key = current.x + dx to current.z + dz
                if (key in seen || maxOf(abs(key.first - anchor.x), abs(key.second - anchor.z)) > PACKET_RADIUS) return@forEach
                (1 downTo -2).asSequence().map { dy -> BlockPos(key.first, current.y + dy, key.second) }
                    // Every hop must also work back toward the route anchor. A one-way drop
                    // can otherwise produce an apparently valid recruit trapped below the witness.
                    .firstOrNull { local.allowsRoundTrip(current.point(), it.point()) }
                    ?.let { seen.add(key); queue.add(it) }
            }
        }
        return positions.takeIf { it.size == count }.orEmpty()
    }

    fun exactColumn(level: ServerLevel, body: BlockPos): Boolean = VirtualCampaignTerrain(level, 0)
        .spawnCell(VirtualReachability.Point(body.x, body.y, body.z)) == VirtualReachability.Cell.CLEAR

    fun loadedRectangle(level: ServerLevel, first: BlockPos, second: BlockPos, margin: Int = 6): Boolean {
        val minChunkX = (minOf(first.x, second.x) - margin) shr 4
        val maxChunkX = (maxOf(first.x, second.x) + margin) shr 4
        val minChunkZ = (minOf(first.z, second.z) - margin) shr 4
        val maxChunkZ = (maxOf(first.z, second.z) + margin) shr 4
        for (chunkX in minChunkX..maxChunkX) for (chunkZ in minChunkZ..maxChunkZ) {
            if (level.chunkSource.getChunkNow(chunkX, chunkZ) == null) return false
        }
        return true
    }
}
