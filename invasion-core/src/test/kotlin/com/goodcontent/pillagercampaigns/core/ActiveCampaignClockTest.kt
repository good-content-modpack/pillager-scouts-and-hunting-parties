package com.goodcontent.pillagerscouts.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ActiveCampaignClockTest {
    private val rules = InvasionRules(waveProgressTimeoutTicks = 60, activeIdleTicks = 110, assaultActiveTicks = 1_000)
    private val spec = InvasionRuntimeSpec.create(rules, listOf(RecruitSpec("minecraft:pillager", 2, 0, RecruitRole.RANGED)))
    private val home = BlockPoint("minecraft:overworld", 0, 64, 0)
    private fun player(pos: BlockPoint = home) = PlayerObservation("owner", true, true, true, pos)

    private fun started(): InvasionDirector {
        val waves = listOf(
            WavePlan(0, 6, listOf(MemberPlan("first", "minecraft:pillager", 2)), 1, 1, 0L, 0L),
            WavePlan(1, 6, listOf(MemberPlan("second", "minecraft:pillager", 2, 1))),
        )
        val invasion = InvasionState("battle", EncounterKind.ASSAULT, "owner", listOf("owner"), 0,
            waves, phase = InvasionPhase.ACTIVE, activeTicks = 20, lastCombatActiveTick = 0,
            routeTarget = home, anchor = home.copy(x = 40), warningIssued = true)
        return InvasionDirector.restore(DirectorSnapshot(worldSeed = 1, tick = 20,
            tracks = linkedMapOf("owner" to PlayerPressureTrack("owner", eligibleTicks = 20, invasion = invasion))), spec)
    }

    @Test fun `offline pause and reload do not spend wave or idle deadline`() {
        val director = started()
        assertTrue(director.transition(DirectorFrame(1_000)).effects.isEmpty())
        val resumed = InvasionDirector.restore(director.snapshot(), spec)
        assertTrue(resumed.transition(DirectorFrame(39, listOf(player()))).events.none { it.type == "wave_advanced" })
        assertEquals(59, resumed.snapshot().invasionFor("owner")!!.activeTicks)
        assertTrue(resumed.transition(DirectorFrame(1, listOf(player()))).events.any { it.type == "wave_advanced" })
        assertFalse(resumed.transition(DirectorFrame(49, listOf(player()))).effects.any { it.kind == EffectKind.RETIRE })
        assertTrue(resumed.transition(DirectorFrame(1, listOf(player()))).effects.any { it.kind == EffectKind.RETIRE })
    }

    @Test fun `remaining participant reaches arrival on the persisted encounter clock after owner disconnects`() {
        val timed = InvasionRuntimeSpec.create(rules.copy(assaultWarningSurfaceTicks = 10), spec.recruits)
        val member = MemberPlan("first", "minecraft:pillager", 2)
        val wave = WavePlan(0, 6, listOf(member), queuedMembers = 1)
        val origin = home.copy(x = 600)
        val oldAnchor = home.copy(x = 40)
        val invasion = InvasionState("party", EncounterKind.ASSAULT, "owner", listOf("owner", "friend"), 0,
            listOf(wave), phase = InvasionPhase.READY_TO_MATERIALIZE, routeTarget = home,
            anchor = oldAnchor, strategicOrigin = origin, strategicJourneyTotalMilliBlocks = 1_000,
            strategicTravelMilliBlocks = 1_000, scheduledArrivalEligibleTick = 50, routePursuedPlayerId = "owner")
        val pending = DirectorEffect("stale", EffectKind.MATERIALIZE, "owner", "party", anchor = oldAnchor, members = listOf(member))
        val original = InvasionDirector.restore(DirectorSnapshot(worldSeed = 1,
            tracks = linkedMapOf("owner" to PlayerPressureTrack("owner", eligibleTicks = 20, invasion = invasion),
                "friend" to PlayerPressureTrack("friend", eligibleTicks = 9_000, joinedInvasionId = "party")),
            pendingEffects = linkedMapOf("stale" to pending)), timed)
        original.transition(DirectorFrame(1_000))
        val resumed = InvasionDirector.restore(original.snapshot(), timed)
        val friend = player().copy(playerId = "friend")
        val switched = resumed.transition(DirectorFrame(19, listOf(friend)))
        assertTrue(switched.effects.none { it.effectId == "stale" })
        with(resumed.snapshot().invasionFor("friend")!!) {
            assertEquals(39, encounterEligibleTick)
            assertEquals("friend", routePursuedPlayerId)
            assertEquals(0, waves.single().queuedMembers)
        }
        val route = StrategicRouteObservation("owner", "party", home, 1_020, listOf(oldAnchor))
        val ready = resumed.transition(DirectorFrame(1, listOf(friend), strategicRoutes = listOf(route)))
        val warning = ready.effects.single { it.kind == EffectKind.WARN }
        resumed.transition(DirectorFrame(0, effectResults = listOf(EffectResult(warning.effectId))))
        assertTrue(resumed.transition(DirectorFrame(9, listOf(friend))).effects.none { it.kind == EffectKind.MATERIALIZE })
        assertTrue(resumed.transition(DirectorFrame(1, listOf(friend))).effects.any { it.kind == EffectKind.MATERIALIZE })
        assertEquals(20, resumed.snapshot().tracks.getValue("owner").eligibleTicks)
    }

    @Test fun `late normal proof waits for successful warning and lead after save and offline pause`() {
        val warningSpec = InvasionRuntimeSpec.create(rules.copy(
            scoutWindowMinTicks = 10_000, scoutWindowMaxTicks = 10_000,
            assaultWindowMinTicks = 100, assaultWindowMaxTicks = 100, assaultWarningSurfaceTicks = 10,
        ), spec.recruits)
        val director = InvasionDirector.create(7, warningSpec)
        director.transition(DirectorFrame(0, listOf(player())))
        val id = director.activeInvasionIdFor("owner")!!
        val late = director.transition(DirectorFrame(130, listOf(player()), strategicRoutes = listOf(
            StrategicRouteObservation("owner", id, home, 130, listOf(home.copy(x = 40))),
        )))
        assertEquals(listOf(EffectKind.WARN), late.effects.map { it.kind })
        val retry = director.transition(DirectorFrame(0, effectResults = listOf(EffectResult(late.effects.single().effectId, false))))
        assertEquals(listOf(EffectKind.WARN), retry.effects.map { it.kind })
        assertTrue(director.transition(DirectorFrame(100, listOf(player()))).effects.none { it.kind == EffectKind.MATERIALIZE })
        director.transition(DirectorFrame(0, effectResults = listOf(EffectResult(retry.effects.single().effectId))))
        val resumed = InvasionDirector.restore(director.snapshot(), warningSpec)
        resumed.transition(DirectorFrame(2_000))
        assertTrue(resumed.transition(DirectorFrame(9, listOf(player()))).effects.isEmpty())
        assertTrue(resumed.transition(DirectorFrame(1, listOf(player()))).effects.any { it.kind == EffectKind.MATERIALIZE })
    }

    @Test fun `fully materialized encounter can progress and expire while its moved route is unresolved`() {
        val director = started()
        val moved = player(home.copy(x = 200))
        val relocated = director.transition(DirectorFrame(40, listOf(moved)))
        assertTrue(relocated.events.any { it.type == "wave_advanced" })
        val active = director.snapshot().invasionFor("owner")!!
        assertEquals("battle", active.invasionId)
        assertEquals(InvasionPhase.APPROACHING, active.phase)
        assertEquals(1, active.currentWave)
        assertTrue(active.anchor == null)
        val resumed = InvasionDirector.restore(director.snapshot(), spec)
        assertTrue(resumed.transition(DirectorFrame(50, listOf(moved))).effects.any { it.kind == EffectKind.RETIRE })
    }
}
