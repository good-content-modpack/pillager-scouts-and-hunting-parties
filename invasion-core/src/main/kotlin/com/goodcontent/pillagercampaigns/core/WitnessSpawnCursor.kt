package com.goodcontent.pillagercampaigns.core

import com.goodcontent.pillagercampaigns.core.VirtualReachability.Point
import kotlin.math.abs

/** Incrementally considers witness points, preserving the original first-eligible ordering. */
class WitnessSpawnCursor(private val path: List<Point>, private val band: IntRange) {
    private var next = 0
    val exhausted: Boolean get() = next >= path.size

    fun scan(maxScanned: Int, maxProbes: Int, preflight: (Point) -> Boolean, validate: (Point) -> Boolean): Point? {
        require(maxScanned > 0 && maxProbes > 0)
        val goal = path.lastOrNull() ?: return null
        var scanned = 0
        var probed = 0
        while (!exhausted && scanned < maxScanned && probed < maxProbes) {
            val point = path[next++]
            scanned++
            if (maxOf(abs(point.x - goal.x), abs(point.z - goal.z)) !in band || !preflight(point)) continue
            probed++
            if (validate(point)) return point
        }
        return null
    }
}
