package com.goodcontent.pillagerscouts.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class SnapshotOwnershipTest {
    @Test fun `typed snapshot keeps all save bytes while copies cannot mutate retained authority`() {
        val pos = BlockPoint("minecraft:overworld", -5, 63, 4)
        val observed = linkedMapOf("-5,4" to SurfaceCell(-5, 63, 4))
        val members = mutableListOf(MemberPlan("member", "minecraft:pillager", 1))
        val party = mutableListOf("owner", "friend")
        val invasion = InvasionState("id", EncounterKind.SCOUT, "owner", party, 0,
            listOf(WavePlan(0, 1, members)), observedCells = observed, surfaceObservationComplete = true,
            usedAnchors = mutableListOf(pos), strategicRoute = mutableListOf(pos),
            defeatedMemberIds = linkedSetOf("already_dead"))
        val original = DirectorSnapshot(worldSeed = 27, campaignGeneration = 4,
            tracks = linkedMapOf("owner" to PlayerPressureTrack("owner", invasion = invasion)),
            regionalPresence = linkedMapOf("owner" to RegionalPresence().also { it.record(pos) }),
            pendingEffects = linkedMapOf("pending" to DirectorEffect("pending", EffectKind.MATERIALIZE,
                "owner", "id", members = members, participantPlayerIds = party)))
        val wire = Json { encodeDefaults = true }
        val expected = wire.encodeToString(original)
        val spec = InvasionRuntimeSpec.create(InvasionRules(), listOf(RecruitSpec("minecraft:pillager", 1, 0, RecruitRole.LINE)))
        val engine = InvasionDirector.restore(original, spec)
        assertEquals(expected, wire.encodeToString(engine.snapshot()))
        engine.snapshotTracks().getValue("owner").invasion!!.waves[0].materializedMembers = 7
        val detached = engine.snapshot()
        detached.tracks.getValue("owner").invasion!!.apply {
            defeatedMemberIds.clear()
            usedAnchors.clear()
            strategicRoute.clear()
        }
        detached.regionalPresence.getValue("owner").cells.values.single().ticks = 10_000.0
        detached.pendingEffects.clear()
        observed.clear()
        members.clear()
        party.clear()
        assertEquals(expected, wire.encodeToString(engine.snapshot()))
    }
}
