package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagerscouts.core.EffectResult
import com.goodcontent.pillagerscouts.core.InvasionRules
import java.util.ArrayDeque

internal sealed interface CampaignAdmission {
    data object Wait : CampaignAdmission
    data object Oversized : CampaignAdmission
    data class Completed(val packet: CampaignPacketResult) : CampaignAdmission
}

/** Actual insertions, not issuance. Every packet for one server shares this rolling window. */
internal class CampaignCommitBudget {
    private data class Charge(val tick: Long, val members: Int)
    private val committed = ArrayDeque<Charge>()
    private var reserved = 0
    private var lastTick = Long.MIN_VALUE

    private fun expire(now: Long) {
        if (now < lastTick) committed.clear()
        lastTick = now
        while (committed.firstOrNull()?.let { now - it.tick >= 20L } == true) committed.removeFirst()
    }

    @Synchronized fun recent(now: Long): Int {
        expire(now)
        return committed.sumOf(Charge::members)
    }

    fun attempt(now: Long, members: Int, live: Int, rules: InvasionRules,
                insert: () -> CampaignPacketResult): CampaignAdmission {
        require(members > 0)
        synchronized(this) {
            expire(now)
            if (members > minOf(rules.maximumSpawnsPerTick, rules.maximumSpawnsPerSecond, rules.globalCampaignMobCap)) {
                return CampaignAdmission.Oversized
            }
            val thisTick = committed.filter { it.tick == now }.sumOf(Charge::members)
            if (members > rules.maximumSpawnsPerTick - thisTick - reserved ||
                members > rules.maximumSpawnsPerSecond - committed.sumOf(Charge::members) - reserved ||
                members > rules.globalCampaignMobCap - live - reserved) return CampaignAdmission.Wait
            // A synchronous Forge callback can re-enter the director before this packet is acknowledged.
            reserved += members
        }
        var packet: CampaignPacketResult? = null
        try {
            return CampaignAdmission.Completed(insert().also { packet = it })
        } finally {
            synchronized(this) {
                reserved -= members
                packet?.takeIf { it.rejection == null && it.inserted > 0 }?.let { committed.addLast(Charge(now, it.inserted)) }
            }
        }
    }
}

/** Commit saved director state before running optional announcements and integration observers. */
internal fun completeCampaignEffects(results: List<EffectResult>, notifications: List<() -> Unit>,
                                     acknowledge: (List<EffectResult>) -> Unit,
                                     report: (RuntimeException) -> Unit) {
    if (results.isNotEmpty()) acknowledge(results)
    notifications.forEach { notify ->
        try {
            notify()
        } catch (failure: RuntimeException) {
            report(failure)
        }
    }
}
