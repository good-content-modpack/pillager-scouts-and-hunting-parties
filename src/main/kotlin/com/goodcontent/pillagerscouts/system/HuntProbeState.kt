package com.goodcontent.pillagerscouts.system

/** Tracks an issued path independently of whether the native pathfinder accepted moveTo. */
internal class HuntProbeState<T> {
    private var next = 0
    private var issued: Pair<Int, T?>? = null
    private var blockedDirect: T? = null

    fun choice(stalled: Boolean, failures: Int, position: T? = null): Int {
        issued?.let { (index, endpoint) ->
            // MOVE can return to native combat long enough for the idle window
            // to expire at a successful detour. Recheck the target from there
            // instead of interpreting arrival as a failed probe and reversing.
            if (index != 0 && endpoint != null && position == endpoint) {
                next = 0
                issued = null
            } else if (stalled) {
                failed(index, endpoint)
                issued = null
            }
        }
        return if (stalled || failures > 0) next else 0
    }

    fun started(index: Int, endpoint: T?, complete: Boolean) {
        issued = index to endpoint
        // A partial path can finish normally at the wall, without ever stalling.
        // Don't undo the next lateral detour by walking back to that same endpoint.
        if (index == 0) blockedDirect = if (complete) null else endpoint
    }

    fun failed(index: Int, endpoint: T?) {
        next = (index + 1) % 3
        if (index == 0 && endpoint != null) blockedDirect = endpoint
    }

    fun partialAdvances(index: Int, endpoint: T?, distance: Double, previousDistance: Double): Boolean =
        index == 0 && endpoint != null && endpoint != blockedDirect && distance + 1.0 < previousDistance

    fun reset() {
        next = 0
        issued = null
        blockedDirect = null
    }
}

internal fun huntRetryAfterBudgetDenial(now: Long) = now + 1
