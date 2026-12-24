package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagerscouts.core.BlockPoint
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Cell
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Point
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.levelgen.Heightmap
import kotlin.math.*

/** Pick the fixed departure at dispatch, never an insertion point or permission to spawn. */
internal object CampaignDeparture {
    fun select(level: ServerLevel, target: BlockPoint, proposed: BlockPoint, bandMax: Int): BlockPoint {
        val terrain = VirtualCampaignTerrain(level, 0)
        fun ground(x: Int, z: Int): BlockPoint? {
            val chunk = level.chunkSource.getChunkNow(x shr 4, z shr 4) ?: return null
            val y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x and 15, z and 15) + 1
            val p = Point(x, y, z)
            return if (terrain.cell(p.offset(dy = -1)) == Cell.SUPPORT && terrain.cell(p) == Cell.CLEAR &&
                terrain.cell(p.offset(dy = 1)) == Cell.CLEAR) BlockPoint(target.dimension, x, y, z) else null
        }
        ground(proposed.x, proposed.z)?.let { return it }
        val bearing = atan2((proposed.z - target.z).toDouble(), (proposed.x - target.x).toDouble())
        val radius = bandMax + 16
        var best: BlockPoint? = null
        var bestScore = Int.MAX_VALUE
        // Sample loaded approaches outside the stock spawn band. Prefer dry, low-relief approaches;
        // the full directed path search and insertion-time validation remain mandatory.
        repeat(16) { i ->
            val angle = bearing + i * PI / 8
            val scale = radius / max(abs(cos(angle)), abs(sin(angle)))
            val dx = (scale * cos(angle)).roundToInt()
            val dz = (scale * sin(angle)).roundToInt()
            val end = ground(target.x + dx, target.z + dz) ?: return@repeat
            var score = 0
            var lastY = target.y
            for (step in 1..8) {
                val sample = if (step == 8) end else ground(target.x + dx * step / 8, target.z + dz * step / 8)
                if (sample == null) score += 32 else { score += abs(lastY - sample.y); lastY = sample.y }
            }
            if (score < bestScore) { bestScore = score; best = end }
        }
        // The original column may exist on disk even when no live candidate is available.
        return best ?: proposed
    }
}
