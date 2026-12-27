package com.goodcontent.pillagerscouts.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RosterCapacityTest {
    private val pillager = RecruitSpec("minecraft:pillager", 2, 0, RecruitRole.RANGED, weight = 4)
    private val skirmisher = RecruitSpec("takesapillage:skirmisher", 2, 0, RecruitRole.LINE,
        weight = 2, maximumPerSquad = 3, optional = true)
    private val archer = RecruitSpec("takesapillage:archer", 2, 1, RecruitRole.RANGED,
        weight = 2, maximumPerSquad = 3, optional = true)

    @Test fun `normal tier zero assault fits three and maximum size groups with or without optional recruits`() {
        val rules = InvasionRules(
            scoutWindowMinTicks = 200_000, scoutWindowMaxTicks = 200_000,
            assaultWindowMinTicks = 72_000, assaultWindowMaxTicks = 72_000,
        )
        for ((recruits, expected) in listOf(listOf(pillager, skirmisher, archer) to 27, listOf(pillager) to 24)) {
            for (playerCount in listOf(3, 12)) {
                val players = (0 until playerCount).map { player ->
                    PlayerObservation("p$player", true, true, true, BlockPoint("minecraft:overworld", player, 64, 0))
                }
                val director = InvasionDirector.create(77, InvasionRuntimeSpec.create(rules, recruits))
                director.transition(DirectorFrame(0, players = players))
                // The ordinary dispatch lead is 768 blocks at 0.05 blocks/tick.
                val dispatch = director.transition(DirectorFrame(72_000 - 15_360L, players = players))
                assertEquals(1, dispatch.events.count { it.type == "assault_dispatched" })
                val invasion = director.snapshot().tracks.values.mapNotNull(PlayerPressureTrack::invasion).single()
                assertEquals(0, invasion.intensity)
                assertEquals(players.map(PlayerObservation::playerId).sorted(), invasion.participantPlayerIds)
                assertEquals(List(3) { expected }, invasion.waves.map { it.members.size })
                for (wave in invasion.waves) {
                    assertTrue(wave.members.sumOf(MemberPlan::cost) <= wave.budget)
                    assertEquals(expected, wave.members.map(MemberPlan::memberId).distinct().size)
                    for ((id, members) in wave.members.groupBy(MemberPlan::recruitId)) {
                        val recruit = recruits.single { it.entityId == id }
                        assertEquals(0, recruit.unlockIntensity)
                        assertTrue(members.size <= recruit.maximumPerSquad)
                    }
                }
            }
        }
    }

    @Test fun `small required cap shrinks a scout but an unaffordable baseline is rejected before dispatch`() {
        val rules = InvasionRules(scoutWindowMinTicks = 0, scoutWindowMaxTicks = 0)
        val player = PlayerObservation("p", true, true, true, BlockPoint("minecraft:overworld", 0, 64, 0))
        val director = InvasionDirector.create(1, InvasionRuntimeSpec.create(rules, listOf(pillager.copy(maximumPerSquad = 2))))
        director.transition(DirectorFrame(0, players = listOf(player)))
        assertEquals(2, director.snapshot().tracks.getValue("p").invasion!!.waves.single().members.size)
        assertFailsWith<IllegalArgumentException> {
            InvasionDirector.create(1, InvasionRuntimeSpec.create(rules, listOf(pillager.copy(cost = 4), skirmisher)))
        }
    }

    @Test fun `weighted picks leave enough affordable slots even after the cheapest recruit is exhausted`() {
        val cheap = pillager.copy(cost = 1, maximumPerSquad = 1)
        val middle = RecruitSpec("example:main", 3, 0, RecruitRole.LINE, maximumPerSquad = 2)
        val expensive = RecruitSpec("example:expensive", 4, 0, RecruitRole.LINE, weight = 1_000)
        for (seed in 0L..31L) {
            val plan = RosterPlanner.planWave(listOf(cheap, middle, expensive), EncounterKind.ASSAULT, 0, 0, 3, "test", seed)
            assertEquals(mapOf(cheap.entityId to 1, middle.entityId to 2), plan.members.groupingBy(MemberPlan::recruitId).eachCount())
            assertEquals(7, plan.members.sumOf(MemberPlan::cost))
        }
    }

    @Test fun `runtime roster allows the largest safe weighted draw and rejects overflowing totals`() {
        val heavyWeight = pillager.copy(weight = Int.MAX_VALUE - 2)
        InvasionRuntimeSpec.create(InvasionRules(), listOf(heavyWeight, skirmisher)).requireValid()
        assertEquals(3, RosterPlanner.planWave(listOf(heavyWeight, skirmisher), EncounterKind.SCOUT, 0, 0, 3, "bounds", 0).members.size)
        assertFailsWith<IllegalArgumentException> {
            InvasionRuntimeSpec.create(InvasionRules(), listOf(heavyWeight.copy(weight = Int.MAX_VALUE - 1), skirmisher)).requireValid()
        }
    }
}
