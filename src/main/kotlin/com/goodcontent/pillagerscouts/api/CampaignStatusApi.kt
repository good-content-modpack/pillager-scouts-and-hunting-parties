package com.goodcontent.pillagerscouts.api

import com.goodcontent.pillagerscouts.core.DirectorSnapshot
import com.goodcontent.pillagerscouts.core.InvasionOutcome
import com.goodcontent.pillagerscouts.core.InvasionPhase
import com.goodcontent.pillagerscouts.core.invasionFor
import com.goodcontent.pillagerscouts.data.PillagerWorldData
import net.minecraft.server.level.ServerPlayer

/** A read-only, terrain-free view of the pressure directed at one player. */
object CampaignStatusApi {
    enum class PressureState { QUIET, GATHERING, APPROACHING, MATERIALIZED, SURVIVED }

    @JvmStatic
    fun state(player: ServerPlayer): PressureState =
        state(PillagerWorldData.get(player.server).snapshot(), player.uuid.toString())

    internal fun state(snapshot: DirectorSnapshot, playerId: String): PressureState {
        val track = snapshot.tracks[playerId] ?: return PressureState.QUIET
        val idle = if (track.eligibleTicks > 0) PressureState.GATHERING else PressureState.QUIET
        val invasion = snapshot.invasionFor(playerId) ?: return idle
        return when (invasion.phase) {
            InvasionPhase.WARNED -> PressureState.GATHERING
            InvasionPhase.APPROACHING, InvasionPhase.READY_TO_MATERIALIZE -> PressureState.APPROACHING
            InvasionPhase.ACTIVE -> PressureState.MATERIALIZED
            InvasionPhase.RETIRING -> if (invasion.pendingOutcome == InvasionOutcome.CLEARED) PressureState.SURVIVED else idle
        }
    }
}
