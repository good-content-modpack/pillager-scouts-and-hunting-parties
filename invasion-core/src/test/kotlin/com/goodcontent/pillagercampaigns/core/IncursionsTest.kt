package com.goodcontent.pillagerscouts.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.test.*

class IncursionsTest {
    private val rules = InvasionRules()
    private val spec = InvasionRuntimeSpec.create(rules, IncursionUnit.entries.map { it.recruit() })
    private val point = BlockPoint("minecraft:overworld", -1, 64, -1)
    private val player = PlayerObservation("player", true, true, true, point)

    @Test fun `cells are seeded exclusive continuous across negative coordinates and evenly weighted`() {
        val counts = mutableMapOf<IncursionForce, Int>()
        var changed = 0
        for (x in -64..64) for (z in -64..64) {
            val i = 1024 * x - 32
            val j = 1024 * z - 32
            val region = IncursionForce.at(101L, i, j)
            assertEquals(region, IncursionForce.at(101L, i + 31, j + 31))
            if (region != IncursionForce.at(102L, i, j)) changed++
            counts[region] = counts.getOrDefault(region, 0) + 1
        }
        assertTrue(changed > 9000)
        IncursionForce.entries.forEach { assertTrue(counts.getValue(it) in 4900..6150) }
    }

    @Test fun `opening lineups match the approved solo reference encounters`() {
        fun counts(force: IncursionForce, kind: EncounterKind) = RegionalRoster.plan(spec, force, kind, 0, 0,
            EncounterPolicy.memberCount(kind, 0, 1, rules)).members.groupingBy { it.recruitId }.eachCount()
        assertEquals(mapOf("minecraft:pillager" to 4, "takesapillage:skirmisher" to 1),
            counts(IncursionForce.PILLAGERS, EncounterKind.SCOUT))
        assertEquals(mapOf("rats:ratlantean_ratbot" to 3), counts(IncursionForce.RATLANTEANS, EncounterKind.SCOUT))
        assertEquals(mapOf("goety:blastling" to 3, "goety:watchling" to 1), counts(IncursionForce.ENDERLINGS, EncounterKind.SCOUT))
        assertEquals(mapOf("minecraft:pillager" to 13, "takesapillage:skirmisher" to 3),
            counts(IncursionForce.PILLAGERS, EncounterKind.ASSAULT))
        assertEquals(mapOf("rats:ratlantean_ratbot" to 10), counts(IncursionForce.RATLANTEANS, EncounterKind.ASSAULT))
        assertEquals(mapOf("goety:blastling" to 9, "goety:watchling" to 4), counts(IncursionForce.ENDERLINGS, EncounterKind.ASSAULT))
    }

    @Test fun `all solo and grouped plans fit both budgets and keep specialists exceptional`() {
        val byId = IncursionUnit.entries.associateBy { it.id }
        for (force in IncursionForce.entries) for (kind in EncounterKind.entries) for (tier in 0..5) for (players in 1..12) {
            val size = EncounterPolicy.memberCount(kind, tier, players, rules)
            for (wave in 0..if (kind == EncounterKind.SCOUT) 0 else 2) {
                val plan = RegionalRoster.plan(spec, force, kind, tier, wave, size)
                val units = plan.members.map { byId.getValue(it.recruitId) }
                val budget = RegionalRoster.budget(kind, size, wave, tier)
                val info = "$force $kind $tier $players $wave $budget $units"
                assertTrue(units.all { it.force == force }, info)
                assertTrue(units.size <= if (kind == EncounterKind.SCOUT) 12 else 48, info)
                assertTrue(abs(units.sumOf { it.hp } - budget.hp) <= budget.hp * .1, info)
                val damage = plan.members.sumOf { member ->
                    val unit = byId.getValue(member.recruitId)
                    assertTrue(!member.basicCrossbow || unit == IncursionUnit.PILLAGER && tier > 0, info)
                    val expected = if (unit == IncursionUnit.PILLAGER && tier > 0 && !member.basicCrossbow)
                        6.0 * 20 / 40 else unit.dps
                    assertEquals(expected, RegionalRoster.paperDps(member, tier), info)
                    expected
                }
                assertTrue(abs(damage - budget.dps) <= budget.dps * .1 + .0001, info)
                val special = units.filter { it.specialist }
                if (tier == 0 || wave == 0 || kind == EncounterKind.SCOUT) assertTrue(special.isEmpty(), info)
                else if (wave == 2) assertEquals(1, special.size, info)
                else assertEquals(if (force == IncursionForce.ENDERLINGS) 1 else 0, special.size, info)
            }
        }
    }

    @Test fun `advanced crossbow issuance is budgeted and survives save restore`() {
        val wave = RegionalRoster.plan(spec, IncursionForce.PILLAGERS, EncounterKind.ASSAULT, 5, 0, 24)
        val shooters = wave.members.filter { it.recruitId == IncursionUnit.PILLAGER.id }
        assertTrue(shooters.any { it.basicCrossbow } && shooters.any { !it.basicCrossbow })
        assertEquals(wave, Json.decodeFromString<WavePlan>(Json.encodeToString(wave)))
        assertFalse(Json.decodeFromString<MemberPlan>("""{"memberId":"old","recruitId":"minecraft:pillager","cost":2}""").basicCrossbow)
    }

    @Test fun `a missing provider cannot mix a vanilla Enderman into a Pillager roster`() {
        val partial = InvasionRuntimeSpec.create(rules, spec.recruits.filterNot { it.entityId.startsWith("goety:") })
        val seed = (0L..100L).first { IncursionForce.at(it, point.x, point.z) == IncursionForce.ENDERLINGS }
        val director = InvasionDirector.create(seed, partial)
        director.transition(DirectorFrame(0, listOf(player), commands = listOf(DirectorCommand.Force("player", intensity = 5))))
        val invasion = director.snapshot().invasionFor("player")!!
        assertEquals(IncursionForce.PILLAGERS, invasion.force)
        assertTrue(invasion.members.all { RegionalRoster.forceOf(it.recruitId) == IncursionForce.PILLAGERS })
    }

    @Test fun `destination locks all waves before movement and save restore`() {
        for (seed in 1L..30L) {
            val director = InvasionDirector.create(seed, spec)
            director.transition(DirectorFrame(0, listOf(player), commands = listOf(DirectorCommand.Force("player"))))
            val planned = director.snapshot().invasionFor("player")!!
            assertEquals(IncursionForce.at(seed, point.x, point.z), planned.force)
            val restored = InvasionDirector.restore(Json.decodeFromString(Json.encodeToString(director.snapshot())), spec)
            restored.transition(DirectorFrame(10, listOf(player.copy(position = point.copy(x = 8000)))))
            assertEquals(planned.waves, restored.snapshot().invasionFor("player")!!.waves)
            assertTrue(planned.members.all { RegionalRoster.forceOf(it.recruitId) == planned.force })
        }
    }

    @Test fun `rain and wildlife cannot start the clock and late player contact still gets a visible escape`() {
        val plan = RegionalRoster.plan(spec, IncursionForce.ENDERLINGS, EncounterKind.SCOUT, 0, 0, 3)
        plan.materializedMembers = plan.members.size
        plan.queuedMembers = plan.members.size
        val invasion = InvasionState("late", EncounterKind.SCOUT, "player", listOf("player"), 0, listOf(plan),
            phase = InvasionPhase.ACTIVE, activeTicks = rules.scoutActiveTicks - 40, anchor = point, routeTarget = point)
        val d = InvasionDirector.restore(DirectorSnapshot(worldSeed = 9, tracks = linkedMapOf(
            "player" to PlayerPressureTrack("player", invasion = invasion))), spec)
        d.transition(DirectorFrame(20, listOf(player), combat = listOf(CombatObservation("late"))))
        assertNull(d.hunt("late")!!.contactAt)
        val atLimit = d.transition(DirectorFrame(20, listOf(player), combat = listOf(CombatObservation("late", "player"))))
        assertTrue(atLimit.effects.none { it.kind == EffectKind.RETIRE })
        assertEquals(rules.scoutActiveTicks - 20, d.hunt("late")!!.contactAt)
        assertTrue(d.transition(DirectorFrame(580, listOf(player))).events.any { it.type == "withdrawal" })
        assertTrue(d.transition(DirectorFrame(399, listOf(player))).effects.isEmpty())
        assertEquals(EffectKind.RETIRE, d.transition(DirectorFrame(1, listOf(player))).effects.single().kind)
    }

    @Test fun `contact cannot restart the timer and withdrawal survives reload without reinforcements`() {
        val plan = RegionalRoster.plan(spec, IncursionForce.PILLAGERS, EncounterKind.SCOUT, 0, 0, 3)
        plan.materializedMembers = 1
        plan.queuedMembers = 1
        val invasion = InvasionState("hunt", EncounterKind.SCOUT, "player", listOf("player"), 0, listOf(plan),
            phase = InvasionPhase.ACTIVE, activeTicks = 500, anchor = point, routeTarget = point)
        val d = InvasionDirector.restore(DirectorSnapshot(worldSeed = 9, tracks = linkedMapOf(
            "player" to PlayerPressureTrack("player", invasion = invasion))), spec)
        d.hunt("hunt", true)!!.resisted = true
        val detached = d.snapshot()
        detached.invasionFor("player")!!.hunt!!.resisted = false
        assertTrue(d.hunt("hunt")!!.resisted)
        d.transition(DirectorFrame(599, listOf(player)))
        assertFalse(d.hunt("hunt", true)!!.withdrawing)
        val atDeadline = d.transition(DirectorFrame(1, listOf(player)))
        assertTrue(atDeadline.events.any { it.type == "withdrawal" })
        assertTrue(atDeadline.effects.none { it.kind == EffectKind.MATERIALIZE })
        val resumed = InvasionDirector.restore(Json.decodeFromString(Json.encodeToString(d.snapshot())), spec)
        assertTrue(resumed.hunt("hunt")!!.withdrawing)
        assertTrue(resumed.hunt("hunt")!!.resisted)
        val retired = resumed.transition(DirectorFrame(400, listOf(player)))
        assertEquals(EffectKind.RETIRE, retired.effects.single().kind)
        assertEquals(InvasionOutcome.CLEARED, resumed.invasionSnapshot("hunt")!!.pendingOutcome)
    }
}
