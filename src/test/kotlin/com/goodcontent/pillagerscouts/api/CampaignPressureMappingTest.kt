package com.goodcontent.pillagerscouts.api

import com.goodcontent.pillagerscouts.core.*
import com.goodcontent.pillagerscouts.api.CampaignStatusApi.PressureState.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CampaignPressureMappingTest {
    @Test fun exposesAllStableStates() {
        assertEquals(5, CampaignStatusApi.PressureState.entries.size)
        assertEquals(listOf("QUIET", "GATHERING", "APPROACHING", "MATERIALIZED", "SURVIVED"),
            CampaignStatusApi.PressureState.entries.map { it.name })
    }

    @Test fun bothAssaultParticipantsSeeSameLivePhaseAfterSnapshotCopy() {
        val invasion = InvasionState("group", EncounterKind.ASSAULT, "primary", listOf("primary", "joined"), 0,
            emptyList(), phase = InvasionPhase.APPROACHING)
        val snap = DirectorSnapshot(worldSeed = 1, tracks = linkedMapOf(
            "primary" to PlayerPressureTrack("primary", invasion = invasion),
            "joined" to PlayerPressureTrack("joined", joinedInvasionId = "group")))
        val reloaded = InvasionDirector.restore(snap, InvasionRuntimeSpec.create(InvasionRules(),
            listOf(RecruitSpec("minecraft:pillager", 2, 0, RecruitRole.RANGED)))).snapshot()
        for (id in listOf("primary", "joined")) assertEquals(APPROACHING, CampaignStatusApi.state(reloaded, id))
        reloaded.tracks.getValue("primary").invasion!!.phase = InvasionPhase.ACTIVE
        for (id in listOf("primary", "joined")) assertEquals(MATERIALIZED, CampaignStatusApi.state(reloaded, id))
    }

    @Test fun idlePressureAndRetirementNeverInferSurvivalFromDifficultyOrDeath() {
        val track = PlayerPressureTrack("player", eligibleTicks = 20, outcomeAdjustment = -1)
        val snap = DirectorSnapshot(worldSeed = 1, tracks = linkedMapOf("player" to track))
        assertEquals(GATHERING, CampaignStatusApi.state(snap, "player"))
        track.outcomeAdjustment = 1
        assertEquals(GATHERING, CampaignStatusApi.state(snap, "player"))
        val retiring = InvasionState("test", EncounterKind.SCOUT, "player", listOf("player"), 0,
            emptyList(), phase = InvasionPhase.RETIRING)
        track.invasion = retiring
        for (outcome in listOf(null, InvasionOutcome.RETIRED, InvasionOutcome.TARGET_DIED)) {
            retiring.pendingOutcome = outcome
            assertEquals(GATHERING, CampaignStatusApi.state(snap, "player"))
        }
        retiring.pendingOutcome = InvasionOutcome.CLEARED
        assertEquals(SURVIVED, CampaignStatusApi.state(snap, "player"))
    }
}
