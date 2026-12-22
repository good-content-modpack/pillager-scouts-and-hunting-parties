package com.bettercontent.betterpillagercampaigns.system

import com.bettercontent.pillagercampaigns.core.VirtualReachability
import com.bettercontent.pillagercampaigns.core.VirtualReachability.Cell
import com.bettercontent.pillagercampaigns.core.VirtualReachability.Point
import net.minecraft.core.BlockPos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CampaignApproachTest {
    @Test fun `only a connected bridge or tunnel produces marks ending at the spawn anchor`() {
        val origin = Point(0, 1, 0)
        val target = Point(8, 1, 0)
        val anchor = BlockPos(7, 1, 0)
        fun route(bridge: Boolean, tunnel: Boolean, sealed: Boolean): List<BlockPos> {
            val search = VirtualReachability(origin, VirtualReachability.Bounds(-2..10, -8..6, -3..3),
                { it == target }, { it.lowerBoundTo(target) }, 1000, { p ->
                    // A single dry corridor with an impassable gap, or steps under a covered crossing.
                    val floor = if (tunnel) -minOf(p.x, 8 - p.x, 3) else 0
                    when {
                        p.z != 0 || p.x !in 0..8 || sealed && p.x == 5 -> Cell.OBSTACLE
                        !bridge && !tunnel && p.x in 2..6 -> Cell.OBSTACLE
                        p.y == floor -> Cell.SUPPORT
                        p.y in floor + 1..floor + 3 -> Cell.CLEAR
                        else -> Cell.OBSTACLE
                    }
                }, retainWitness = true)
            val result = search.advance(1000)
            if (sealed || !bridge && !tunnel) assertEquals(VirtualReachability.Result.Unreachable, result)
            else assertEquals(VirtualReachability.Result.Reachable(target), result)
            return VirtualCampaignRouting.approachPrefix(search.witness, if (tunnel) anchor.below() else anchor)
        }
        assertTrue(route(false, false, false).isEmpty())
        assertTrue(route(true, false, true).isEmpty())
        assertEquals((0..7).map { BlockPos(it, 1, 0) }, route(true, false, false))
        val covered = route(false, true, false)
        assertEquals(BlockPos(4, -2, 0), covered[4])
        assertEquals(anchor.below(), covered.last())
        assertTrue(VirtualCampaignRouting.approachPrefix(listOf(origin, target), anchor).isEmpty())
    }
}
