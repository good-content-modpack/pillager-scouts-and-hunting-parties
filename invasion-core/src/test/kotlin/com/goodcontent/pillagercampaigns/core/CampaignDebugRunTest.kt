package com.goodcontent.pillagerscouts.core

import kotlin.test.*

class CampaignDebugRunTest {
    private val spec = InvasionRuntimeSpec.create(InvasionRules(), listOf(RecruitSpec("minecraft:pillager", 2, 0, RecruitRole.RANGED)))
    private val here = BlockPoint("minecraft:overworld", 0, 64, 0)
    private val player = PlayerObservation("operator", true, true, true, here)
    private val world = DirectorSnapshot(worldSeed = 21, tracks = linkedMapOf(
        "operator" to PlayerPressureTrack("operator", eligibleTicks = 1234), "other" to PlayerPressureTrack("other", eligibleTicks = 789)))
    private fun newRun(fast: Boolean = true) = CampaignDebugRun(player.playerId, fast, world, spec) { _, proposed -> proposed }
    private fun route(run: CampaignDebugRun) = StrategicRouteObservation(player.playerId, run.id, here, run.tick, listOf(here.copy(x = 60)))

    @Test fun `two minute escalation uses verified travel warning and three fully admitted waves without saving it`() {
        val before = world.toString()
        val run = newRun()
        val arrivals = mutableMapOf<Int, Int>()
        var warned = -1
        var sawTravel = false
        for (second in 1..130) {
            repeat(20) { run.recordPresence(here) }
            val observed = run.observe(player.copy(regionFamiliar = false))
            assertEquals(second >= 10, observed.regionFamiliar)
            val invasion = run.track.invasion
            if (invasion != null && invasion.strategicTravelMilliBlocks in 1 until invasion.strategicJourneyTotalMilliBlocks)
                sawTravel = true
            val proof = if (second == 46) listOf(route(run)) else emptyList()
            val result = run.transition(DirectorFrame(20, listOf(observed), strategicRoutes = proof))
            val acknowledgements = result.effects.map {
                assertEquals(run.id, it.invasionId)
                when (it.kind) {
                    EffectKind.WARN -> { assertEquals(-1, warned); warned = second }
                    EffectKind.MATERIALIZE -> {
                        assertTrue(warned > 0 && second - warned >= 15)
                        assertTrue(it.members.size in 1..6)
                        arrivals.putIfAbsent(it.waveIndex, second)
                    }
                    else -> fail("Premature retirement")
                }
                EffectResult(it.effectId)
            }
            if (acknowledgements.isNotEmpty()) run.transition(DirectorFrame(0, effectResults = acknowledgements))
        }
        assertTrue(sawTravel)
        assertEquals(46, warned)
        assertEquals(mapOf(0 to 61, 1 to 91, 2 to 121), arrivals)
        val invasion = assertNotNull(run.track.invasion)
        assertFalse(invasion.adminExpedited)
        assertTrue(invasion.waves.all { it.materializedMembers == 16 })
        assertTrue(invasion.defeatedMemberIds.isEmpty())
        assertEquals(before, world.toString())
        assertEquals(1500L, spec.rules.waveProgressTimeoutTicks)
        assertNotEquals(run.id, newRun().id)
    }

    @Test fun `pause advance and caps cannot forge routes deaths or unfinished waves`() {
        val run = newRun(false)
        fun step(proof: Boolean = false, cap: Int = 0) = run.transition(DirectorFrame(20, listOf(player),
            strategicRoutes = if (proof) listOf(route(run)) else emptyList(), liveCampaignMobs = cap))
        assertNull(run.control("pause"))
        assertNotNull(run.control("pause"))
        assertNotNull(run.control("advance"))
        step()
        assertEquals(1234L, run.track.eligibleTicks)
        assertNull(run.control("resume"))
        assertNotNull(run.control("resume"))
        step()
        assertNull(run.control("advance"))
        assertNotNull(run.control("advance"))
        repeat(4) { assertTrue(step().effects.isEmpty()) }
        val warning = step(true).effects.single()
        assertEquals(EffectKind.WARN, warning.kind)
        run.transition(DirectorFrame(0, effectResults = listOf(EffectResult(warning.effectId))))
        assertNull(run.control("advance"))
        assertTrue(step(cap = 96).effects.isEmpty())
        assertNotNull(run.control("advance"))
        repeat(3) { n ->
            val packet = step().effects.single()
            run.transition(DirectorFrame(0, effectResults = listOf(EffectResult(packet.effectId))))
            if (n < 2) assertNotNull(run.control("advance"))
        }
        assertNull(run.control("advance"))
        assertEquals(1, step().effects.single().waveIndex)
        val invasion = assertNotNull(run.track.invasion)
        assertTrue(invasion.defeatedMemberIds.isEmpty())
        assertNotNull(run.control("pause", pendingDeath = true))
        assertFalse(run.paused)
        run.transition(DirectorFrame(0, targetDeaths = listOf(TargetDeathObservation(player.playerId))))
        assertNotNull(run.control("pause"))
        assertFalse(run.paused)
        assertNotNull(run.control("advance"))
        val retire = run.transition(DirectorFrame(600)).effects.single()
        assertEquals(EffectKind.RETIRE, retire.kind)
        run.transition(DirectorFrame(0, effectResults = listOf(EffectResult(retire.effectId))))
        assertTrue(run.finished)
        assertTrue(step().effects.isEmpty())
    }

    @Test fun `advance reports no timer change while waiting for eligible dispatch`() {
        val run = newRun(false)
        val original = run.track.nextAssaultEligibleTick
        assertContains(assertNotNull(run.control("advance")), "eligible dispatch")
        run.track.nextAssaultEligibleTick += 100
        assertNull(run.control("advance"))
        assertEquals(original, run.track.nextAssaultEligibleTick)
        assertContains(assertNotNull(run.control("advance")), "eligible dispatch")
        assertNull(run.track.invasion)
    }

    @Test fun `joined player resolves to host and neither can start a second run`() {
        val run = newRun()
        assertNull(run.control("advance"))
        run.transition(DirectorFrame(20, listOf(player)))
        world.tracks.getValue("operator").invasion = assertNotNull(run.track.invasion)
        world.tracks.getValue("other").joinedInvasionId = run.id
        assertSame(world.invasionFor("operator"), world.invasionFor("other"))
        assertNull(world.invasionFor("missing"))
        for (id in world.tracks.keys) assertFailsWith<IllegalArgumentException> {
            CampaignDebugRun(id, true, world, spec) { _, proposed -> proposed }
        }
    }
}
