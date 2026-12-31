package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagerscouts.core.CombatObservation
import com.goodcontent.pillagerscouts.core.DirectorFrame
import com.goodcontent.pillagerscouts.core.MemberDefeatObservation
import com.goodcontent.pillagerscouts.core.TargetDeathObservation

/** One world's observed facts; snapshot and clear are atomic with respect to observation hooks. */
internal class CampaignCombatJournal {
    private val defeats = linkedSetOf<MemberDefeatObservation>()
    private val combats = linkedSetOf<CombatObservation>()
    private val deaths = linkedSetOf<TargetDeathObservation>()

    @Synchronized fun defeated(invasionId: String, memberId: String) {
        defeats.add(MemberDefeatObservation(invasionId, memberId))
    }

    @Synchronized fun combat(invasionId: String, playerId: String? = null) {
        combats.add(CombatObservation(invasionId, playerId))
    }

    @Synchronized fun died(playerId: String, invasionId: String) {
        deaths.add(TargetDeathObservation(playerId, invasionId))
    }

    @Synchronized fun drain(): DirectorFrame? {
        if (defeats.isEmpty() && combats.isEmpty() && deaths.isEmpty()) return null
        return DirectorFrame(0, memberDefeats = defeats.toList(), combat = combats.toList(), targetDeaths = deaths.toList())
            .also { defeats.clear(); combats.clear(); deaths.clear() }
    }
}
