package com.goodcontent.pillagerscouts.core

import com.goodcontent.pillagercampaigns.core.VirtualReachability
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Bounds
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Cell
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Point
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Result
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.ceil
import kotlin.random.Random
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InvasionDirectorTest {
    private val rules = InvasionRules(
        scoutWindowMinTicks = 100, scoutWindowMaxTicks = 100,
        assaultWindowMinTicks = 1_000, assaultWindowMaxTicks = 1_000,
        assaultWarningSurfaceTicks = 20, deathGraceTicks = 250,
        waveProgressTimeoutTicks = 50, scoutActiveTicks = 80, assaultActiveTicks = 500,
        activeIdleTicks = 300, targetUnavailableTicks = 40,
        approachMinimumBlocks = 2, approachMaximumBlocks = 4,
    )
    private val roster = listOf(
        RecruitSpec("minecraft:pillager", 2, 0, RecruitRole.RANGED, weight = 4),
        RecruitSpec("takesapillage:archer", 2, 0, RecruitRole.RANGED, optional = true),
        RecruitSpec("takesapillage:skirmisher", 2, 0, RecruitRole.LINE, optional = true),
        RecruitSpec("minecraft:vindicator", 3, 1, RecruitRole.FRONTLINE, weight = 3),
        RecruitSpec("takesapillage:legioner", 3, 1, RecruitRole.FRONTLINE, optional = true),
        RecruitSpec("minecraft:witch", 4, 2, RecruitRole.SUPPORT, maximumPerSquad = 1),
        RecruitSpec("savage_and_ravage:griefer", 4, 2, RecruitRole.LINE, maximumPerSquad = 2, optional = true),
        RecruitSpec("savage_and_ravage:trickster", 4, 2, RecruitRole.SUPPORT, maximumPerSquad = 1, optional = true),
        RecruitSpec("savage_and_ravage:executioner", 5, 3, RecruitRole.ELITE, maximumPerSquad = 1, optional = true),
        RecruitSpec("savage_and_ravage:iceologer", 5, 3, RecruitRole.ELITE, maximumPerSquad = 1, optional = true),
        RecruitSpec("minecraft:evoker", 6, 4, RecruitRole.ELITE, maximumPerSquad = 1),
        RecruitSpec("minecraft:ravager", 8, 5, RecruitRole.ELITE, maximumPerSquad = 1),
    )
    private val spec = InvasionRuntimeSpec.create(rules, roster)

    @Test fun `unproved departures postpone without consuming travel or issuing warnings then dispatch once`() {
        val engine = InvasionDirector.restore(DirectorSnapshot(worldSeed = 42), spec, selectDeparture = null)
        val initial = engine.transition(playerFrame(0).copy(commands = listOf(DirectorCommand.Force("player", EncounterKind.ASSAULT))))
        assertFalse(initial.events.any { it.type == "assault_dispatched" })
        for (reason in listOf("virtual_origin_unknown", "no_virtual_route", "virtual_connected_no_spawn_on_witness")) {
            val state = track(engine).invasion!!
            val failure = StrategicRouteObservation("player", state.invasionId, state.routeTarget!!, 1, emptyList(), reason)
            val result = engine.transition(playerFrame(20000, routes = listOf(failure)))
            assertTrue(result.effects.isEmpty())
            val next = track(engine).invasion!!
            assertNull(next.strategicOrigin)
            assertEquals(0L, next.strategicTravelMilliBlocks)
            assertFalse(next.warningIssued)
            assertTrue(next.departureCandidate != state.departureCandidate)
        }
        val restored = InvasionDirector.restore(engine.snapshot(), spec, selectDeparture = null)
        val state = track(restored).invasion!!
        val target = state.routeTarget!!
        val actual = state.departureCandidate!!.copy(y = 73)
        val proof = StrategicRouteObservation("player", state.invasionId, target, 2, listOf(target.copy(x = 4)),
            provenOrigin = actual, provenGoal = target)
        val dispatch = restored.transition(playerFrame(0, routes = listOf(proof)))
        assertEquals(1, dispatch.events.count { it.type == "assault_dispatched" })
        assertTrue(dispatch.effects.isEmpty())
        val committed = track(restored).invasion!!
        assertEquals(actual, committed.strategicOrigin)
        assertNull(committed.departureCandidate)
        val wait = committed.scheduledArrivalEligibleTick - committed.encounterEligibleTick!!
        assertTrue(wait >= 512000 / rules.assaultStrategicMilliBlocksPerTick)
        assertTrue(restored.transition(playerFrame(wait - rules.assaultWarningSurfaceTicks - 1)).effects.isEmpty())
        val warning = restored.transition(playerFrame(1)).effects.single { it.kind == EffectKind.WARN }
        val arrival = restored.transition(playerFrame(rules.assaultWarningSurfaceTicks, results = listOf(EffectResult(warning.effectId, true)))
            .copy(deploymentTriggers = mapOf(committed.invasionId to "player")))
        assertTrue(arrival.effects.any { it.kind == EffectKind.MATERIALIZE })
        assertEquals(actual, track(restored).invasion!!.strategicOrigin)
    }

    private fun provenAssault(): InvasionDirector {
        val director = InvasionDirector.restore(DirectorSnapshot(worldSeed = 17), spec, selectDeparture = null)
        director.transition(playerFrame(0).copy(commands = listOf(DirectorCommand.Force("player", EncounterKind.ASSAULT))))
        val waiting = track(director).invasion!!
        val goal = waiting.routeTarget!!
        director.transition(playerFrame(0, routes = listOf(StrategicRouteObservation("player", waiting.invasionId, goal, 1,
            listOf(goal.copy(x = 4)), provenOrigin = waiting.departureCandidate, provenGoal = goal))))
        return director
    }

    @Test fun `unattended deployment survives reload and targets an unfamiliar visitor only on a real trigger`() {
        val engine = provenAssault()
        val planned = track(engine).invasion!!
        val away = observation("player", 10000).copy(regionFamiliar = false)
        val departure = engine.transition(DirectorFrame(planned.scheduledArrivalEligibleTick - 20, listOf(away)))
        val warning = departure.effects.single { it.kind == EffectKind.WARN }
        assertEquals(planned.deployment, warning.anchor)
        assertTrue(engine.transition(DirectorFrame(20, effectResults = listOf(EffectResult(warning.effectId)))).effects.isEmpty())
        val snapshot = Json.decodeFromString<DirectorSnapshot>(Json.encodeToString(engine.snapshot()))
        snapshot.tracks["visitor"] = PlayerPressureTrack("visitor", assaultIntensity = 4)
        val restored = InvasionDirector.restore(snapshot, spec, selectDeparture = null)
        assertNotNull(track(restored).invasion!!.waitingSince)
        val visitor = observation("visitor").copy(regionFamiliar = false)
        assertTrue(restored.transition(DirectorFrame(100, listOf(visitor, away))).effects.isEmpty())
        val frame = DirectorFrame(1, listOf(visitor, away), deploymentTriggers = mapOf(planned.invasionId to visitor.playerId))
        val effect = restored.transition(frame).effects.single { it.kind == EffectKind.MATERIALIZE }
        assertEquals(visitor.playerId, effect.playerId)
        assertEquals(0, track(restored).invasion!!.intensity, "A visitor must not reroll the committed roster")
        assertTrue(effect.announceWave && effect.silentArrival, "Record the wave's evidence without sounding the horn")
        assertEquals(planned.deployment, effect.anchor)
        assertEquals(planned.strategicOrigin, track(restored).invasion!!.strategicOrigin)
        assertEquals(planned.invasionId, restored.activeInvasionIdFor(visitor.playerId))
        val beforeInsertion = restored.transition(DirectorFrame(1, targetDeaths = listOf(TargetDeathObservation(visitor.playerId))))
        assertTrue(beforeInsertion.effects.none { it.kind == EffectKind.MATERIALIZE || it.kind == EffectKind.RETIRE })
        assertNull(restored.activeInvasionIdFor(visitor.playerId))
        val next = restored.transition(frame.copy(elapsedTicks = rules.normalPacketSpacingTicks.toLong()))
            .effects.single { it.kind == EffectKind.MATERIALIZE }
        restored.transition(DirectorFrame(0, effectResults = listOf(EffectResult(next.effectId))))
        restored.transition(frame.copy(targetDeaths = listOf(TargetDeathObservation("player"))))
        assertNull(track(restored).invasion!!.pillageUntilTick)
        restored.transition(frame.copy(targetDeaths = listOf(TargetDeathObservation(visitor.playerId))))
        assertNotNull(track(restored).invasion!!.pillageUntilTick)
        acknowledge(restored, restored.transition(DirectorFrame(600)))
        assertEquals(0, track(restored).assaultIntensity)
        assertEquals(3, track(restored, visitor.playerId).assaultIntensity)
        assertNull(restored.activeInvasionIdFor(visitor.playerId))
    }

    @Test fun `unrelated deaths during planning neither change difficulty nor release the reservation`() {
        val director = InvasionDirector.restore(DirectorSnapshot(worldSeed = 17), spec, selectDeparture = null)
        director.transition(playerFrame(0).copy(commands = listOf(DirectorCommand.Force("player", EncounterKind.ASSAULT))))
        val pending = track(director).invasion!!
        assertNull(pending.strategicOrigin)
        val response = director.transition(DirectorFrame(1, targetDeaths = listOf(TargetDeathObservation("player", pending.invasionId))))
        assertTrue(response.effects.isEmpty())
        assertEquals(pending.invasionId, director.activeInvasionIdFor("player"))
        assertEquals(0, track(director).assaultIntensity)
    }

    @Test fun `a disconnected visitor cannot reserve a deployed assault indefinitely across restart`() {
        val director = provenAssault()
        val assault = track(director).invasion!!
        director.transition(DirectorFrame(assault.scheduledArrivalEligibleTick))
        val visitor = observation("visitor").copy(regionFamiliar = false)
        val packet = director.transition(DirectorFrame(1, listOf(visitor), deploymentTriggers = mapOf(assault.invasionId to visitor.playerId)))
        assertTrue(packet.effects.any { it.kind == EffectKind.MATERIALIZE && it.silentArrival })
        acknowledge(director, packet)
        val owner = observation("player").copy(regionFamiliar = false)
        assertTrue(director.transition(DirectorFrame(rules.targetUnavailableTicks - 1, listOf(owner))).effects.isEmpty())
        val restored = InvasionDirector.restore(director.snapshot(), spec, selectDeparture = null)
        val end = restored.transition(DirectorFrame(1, listOf(owner)))
        assertEquals(EffectKind.RETIRE, end.effects.single().kind)
        acknowledge(restored, end)
        for (id in listOf("player", visitor.playerId)) {
            assertNull(restored.activeInvasionIdFor(id))
            assertEquals(0, track(restored, id).assaultIntensity)
        }
    }

    @Test fun `a second assault cannot reserve the same deployment`() {
        // Isolate the reservation check from the independent scout schedule.
        val delayed = InvasionRuntimeSpec.create(rules.copy(scoutWindowMinTicks = 30000, scoutWindowMaxTicks = 30000), roster)
        val engine = InvasionDirector.restore(provenAssault().snapshot(), delayed, selectDeparture = null)
        val site = track(engine).invasion!!.deployment!!
        val other = observation("other", 70)
        engine.transition(DirectorFrame(0, listOf(other), commands = listOf(DirectorCommand.Force("other", EncounterKind.ASSAULT))))
        val waiting = track(engine, "other").invasion!!
        val proof = StrategicRouteObservation("other", waiting.invasionId, waiting.routeTarget!!, 1,
            listOf(site), provenOrigin = waiting.departureCandidate, provenGoal = waiting.routeTarget)
        val result = engine.transition(DirectorFrame(1, listOf(other), strategicRoutes = listOf(proof)))
        assertFalse(result.events.any { it.type == "assault_dispatched" })
        assertNull(track(engine, "other").invasion)
        assertEquals(site, track(engine).invasion!!.deployment)
    }

    @Test fun `offline assault expires after three server days without spawning`() {
        val engine = provenAssault()
        val assault = track(engine).invasion!!
        assertTrue(engine.transition(DirectorFrame(assault.scheduledArrivalEligibleTick)).effects.isEmpty())
        assertTrue(engine.transition(DirectorFrame(71999)).effects.isEmpty())
        assertEquals(EffectKind.RETIRE, engine.transition(DirectorFrame(1)).effects.single().kind)
    }

    @Test fun `an alternative must match the next seeded column and cannot change attack cadence based on detours`() {
        val engine = InvasionDirector.restore(DirectorSnapshot(worldSeed = 55), spec, selectDeparture = null)
        engine.transition(playerFrame(0).copy(commands = listOf(DirectorCommand.Force("player", EncounterKind.SCOUT))))
        val state = track(engine).invasion!!
        val goal = state.routeTarget!!
        val alternate = InvasionDirector.departureCandidate(55, state.invasionId, 1, goal, rules).copy(y = 75)
        val proof = StrategicRouteObservation("player", state.invasionId, goal, 1, listOf(goal.copy(x = 4)),
            provenOrigin = alternate, provenGoal = goal, triedAlternative = true)
        val response = engine.transition(playerFrame(0, routes = listOf(proof)))
        assertEquals(1, response.events.count { it.type == "scout_started" })
        val committed = track(engine).invasion!!
        assertEquals(alternate, committed.strategicOrigin)
        val distance = kotlin.math.hypot((alternate.x - goal.x).toDouble(), (alternate.z - goal.z).toDouble())
        assertEquals(ceil(distance * 1000 / rules.scoutStrategicMilliBlocksPerTick).toLong(), committed.scheduledArrivalEligibleTick)
    }

    @Test fun `exhausted search releases participants and never accepts a nearby or stale witness`() {
        val delayedScouts = InvasionRuntimeSpec.create(rules.copy(scoutWindowMinTicks = 30000, scoutWindowMaxTicks = 30000), roster)
        val engine = InvasionDirector.restore(DirectorSnapshot(worldSeed = 81), delayedScouts, selectDeparture = null)
        val party = listOf(observation("a"), observation("b", 1))
        engine.transition(DirectorFrame(0, party, commands = party.map {
            DirectorCommand.Force(it.playerId, EncounterKind.ASSAULT, expediteTravel = true)
        }))
        repeat(8) { attempt ->
            val state = track(engine, "a").invasion!!
            assertEquals(attempt, state.departureAttempt)
            assertEquals(state.invasionId, track(engine, "b").joinedInvasionId)
            val target = state.routeTarget!!
            val rejected = StrategicRouteObservation("a", state.invasionId, target, attempt.toLong(),
                listOf(target.copy(x = 4)), provenOrigin = target.copy(x = 88), provenGoal = target)
            val transition = engine.transition(DirectorFrame(1, party, strategicRoutes = listOf(rejected)))
            assertTrue(transition.effects.isEmpty())
            assertFalse(transition.events.any { it.type == "assault_dispatched" })
        }
        for (id in listOf("a", "b")) {
            val after = track(engine, id)
            assertNull(after.joinedInvasionId)
            assertTrue(after.invasion?.kind != EncounterKind.ASSAULT)
            assertTrue(after.nextAssaultEligibleTick > after.eligibleTicks)
        }
    }

    @Test fun `unknown distant sites unlock only a bounded frontier and preserve the march across reload`() {
        val engine = InvasionDirector.restore(DirectorSnapshot(worldSeed = 42), spec, selectDeparture = null)
        engine.transition(playerFrame(0).copy(commands = listOf(DirectorCommand.Force("player", EncounterKind.ASSAULT))))
        val first = track(engine).invasion!!
        val goal = first.routeTarget!!
        val missing = StrategicRouteObservation("player", first.invasionId, goal, 0, emptyList(),
            "virtual_origin_unknown", triedAlternative = true)
        repeat(4) { index ->
            assertEquals(index * 2, track(engine).invasion!!.departureAttempt)
            assertTrue(engine.transition(playerFrame(20, routes = listOf(missing))).effects.isEmpty())
        }
        val restored = InvasionDirector.restore(engine.snapshot(), spec, selectDeparture = null)
        val waiting = track(restored).invasion!!
        assertEquals(8, waiting.departureAttempt)
        val center = waiting.departureCandidate!!
        val sites = InvasionDirector.departureSites(42, first.invasionId, 8, goal, center, rules)
        val radii = sites.map { kotlin.math.hypot(it.x.toDouble(), it.z.toDouble()) }
        assertEquals(radii.sortedDescending(), radii)
        assertEquals(128..511, InvasionDirector.departureBand(8, rules))
        val entry = sites.first { kotlin.math.hypot(it.x.toDouble(), it.z.toDouble()) <= 200 }
        val proof = missing.copy(route = listOf(goal.copy(x = 4)), provenGoal = goal, provenOrigin = entry,
            failureReason = null, triedAlternative = false)
        val result = restored.transition(playerFrame(0, routes = listOf(proof)))
        assertEquals(1, result.events.count { it.type == "assault_dispatched" })
        val dispatched = track(restored).invasion!!
        assertEquals(entry, dispatched.strategicOrigin)
        assertTrue(dispatched.scheduledArrivalEligibleTick - dispatched.encounterEligibleTick!! >= 512000 / rules.assaultStrategicMilliBlocksPerTick)
        assertTrue(result.effects.isEmpty())
        // A disconnected shore must not consume the entire frontier search.
        val opposite = InvasionDirector.planningCenter(42, first.invasionId, 9, goal, rules)
        assertEquals(goal.x * 2, opposite.x + center.x)
        assertEquals(goal.z * 2, opposite.z + center.z)
        engine.transition(playerFrame(20, routes = listOf(missing.copy(failureReason = "virtual_terrain_unknown"))))
        val perpendicular = track(engine).invasion!!.departureCandidate!!
        assertEquals(0, (perpendicular.x - goal.x) * (center.x - goal.x) + (perpendicular.z - goal.z) * (center.z - goal.z))
        // Exhausting both pairs releases the party rather than looping inward.
        engine.transition(playerFrame(20, routes = listOf(missing)))
        assertEquals(EncounterKind.SCOUT, track(engine).invasion!!.kind)
        assertTrue(track(engine).nextAssaultEligibleTick > track(engine).eligibleTicks)
    }

    @Test fun `a rejected saved chunk cannot authorize a frontier departure`() {
        val engine = InvasionDirector.restore(DirectorSnapshot(worldSeed = 42), spec, selectDeparture = null)
        engine.transition(playerFrame(0).copy(commands = listOf(DirectorCommand.Force("player", EncounterKind.SCOUT))))
        val scout = track(engine).invasion!!
        val failure = StrategicRouteObservation("player", scout.invasionId, scout.routeTarget!!, 0, emptyList(),
            "virtual_saved_chunk_invalid", triedAlternative = true)
        repeat(4) { engine.transition(playerFrame(20, routes = listOf(failure))) }
        assertEquals(EncounterKind.ASSAULT, track(engine).invasion!!.kind)
        assertTrue(track(engine).nextScoutEligibleTick > track(engine).eligibleTicks)
    }

    @Test fun `site scan is nearest first and clipped at both departure boundaries`() {
        val goal = BlockPoint("minecraft:overworld", 0, 64, 0)
        for (x in listOf(512, 600, 768)) {
            val site = goal.copy(x = x)
            val columns = InvasionDirector.departureColumns(site, goal, 512..768).toList()
            assertEquals(site, columns.first())
            assertEquals(columns.size, columns.distinct().size)
            assertTrue(columns.all { InvasionDirector.withinDepartureSite(site, it) &&
                kotlin.math.hypot(it.x.toDouble(), it.z.toDouble()) in 512.0..768.0 })
            val distances = columns.map { (it.x - x) * (it.x - x) + it.z * it.z }
            assertEquals(distances.sorted(), distances)
            assertTrue(site.copy(z = 1) in columns || x == 768)
            assertFalse(InvasionDirector.withinDepartureSite(site, site.copy(x = x + 9)))
        }
    }

    @Test fun `rounded candidate columns stay strictly inside the strategic band`() {
        val target = BlockPoint("minecraft:overworld", -100, 63, 203)
        repeat(10000) { attempt ->
            val p = InvasionDirector.departureCandidate(17L, "scout", attempt, target, rules)
            assertTrue(kotlin.math.hypot(p.x.toDouble() - target.x, p.z.toDouble() - target.z) in 512.0..768.0)
        }
    }

    @Test fun `fixed 1024 seed corpus is deterministic and clocks remain in authored bands`() {
        val first = (0L..1_023L).map(::timeline)
        val second = (0L..1_023L).map(::timeline)
        assertEquals(first, second)
        first.forEach { timeline ->
            assertTrue(timeline.scoutDue in 7_200L..14_400L)
            assertTrue(timeline.assaultDue in 72_000L..144_000L)
            assertTrue(timeline.scouts >= 4)
            assertTrue(timeline.assaults >= 1)
        }
    }

    @Test fun `eligible clocks pause offline underground delivery waits and transport label is absent`() {
        val engine = InvasionDirector.create(1, fixedSpec())
        engine.transition(playerFrame(50, eligible = false, surface = false))
        assertEquals(0, engine.snapshot().tracks["player"]!!.eligibleTicks)
        engine.transition(playerFrame(100, surface = false))
        val track = engine.snapshot().tracks["player"]!!
        assertEquals(100, track.eligibleTicks)
        assertNull(track.invasion)
        engine.transition(playerFrame(0, surface = true))
        assertEquals(EncounterKind.SCOUT, track(engine).invasion?.kind)
        val descriptor = PlayerObservation.serializer().descriptor
        assertFalse((0 until descriptor.elementsCount).map(descriptor::getElementName).contains("transport"))
    }

    @Test fun `scouts are silent cohesive bounded and withdraw exactly`() {
        val engine = InvasionDirector.create(2, fixedSpec())
        val started = engine.transition(playerFrame(100))
        assertTrue(started.effects.none { it.kind == EffectKind.WARN })
        val invasion = track(engine).invasion!!
        assertEquals(EncounterKind.SCOUT, invasion.kind)
        assertEquals(3, invasion.members.size)
        assertTrue(invasion.members.all { member ->
            roster.first { it.entityId == member.recruitId }.role in setOf(RecruitRole.LINE, RecruitRole.RANGED)
        })
        materializeCurrent(engine)
        engine.transition(playerFrame(79))
        assertEquals(InvasionPhase.ACTIVE, track(engine).invasion!!.phase)
        val retiring = engine.transition(playerFrame(1))
        assertTrue(retiring.effects.any { it.kind == EffectKind.RETIRE })
    }

    @Test fun `failed retirement can be retried after restoring the pending effect`() {
        val engine = InvasionDirector.create(2, fixedSpec())
        engine.transition(playerFrame(100))
        materializeCurrent(engine)
        val first = engine.transition(playerFrame(80)).effects.single { it.kind == EffectKind.RETIRE }
        val repeat = engine.transition(DirectorFrame(0, effectResults = listOf(EffectResult(first.effectId, false))))
            .effects.single { it.kind == EffectKind.RETIRE }
        assertTrue(first.effectId != repeat.effectId)
        val restored = InvasionDirector.restore(engine.snapshot(), fixedSpec())
        assertEquals(InvasionPhase.RETIRING, track(restored).invasion?.phase)
        restored.transition(DirectorFrame(0, effectResults = listOf(EffectResult(repeat.effectId))))
        assertNull(track(restored).invasion)
    }

    @Test fun `policy honors custom scout sizes and extreme intensity without overflow`() {
        val fixed = rules.copy(scoutMinimumMembers = 7, scoutMaximumMembers = 7)
        assertEquals(7, EncounterPolicy.memberCount(EncounterKind.SCOUT, 0, 1, fixed))
        assertEquals(7, EncounterPolicy.memberCount(EncounterKind.SCOUT, fixed.maximumIntensity, 1, fixed))
        val wide = rules.copy(maximumIntensity = 300_000_000, scoutMinimumMembers = 4, scoutMaximumMembers = 8)
        assertEquals(6, EncounterPolicy.memberCount(EncounterKind.SCOUT, 150_000_000, 1, wide))
        assertEquals(8, EncounterPolicy.memberCount(EncounterKind.SCOUT, wide.maximumIntensity, 1, wide))
        assertEquals(24, EncounterPolicy.memberCount(EncounterKind.ASSAULT, wide.maximumIntensity, 1, wide))
        assertEquals(wide.scoutGroupCap, EncounterPolicy.memberCount(EncounterKind.SCOUT, wide.maximumIntensity, Int.MAX_VALUE, wide))
    }

    @Test fun `malformed recruit identifiers and negative population frames are rejected`() {
        for (id in listOf("minecraft:Bad Mob", "mod:a:b", ":missing", "namespace:")) {
            assertFailsWith<IllegalArgumentException> {
                InvasionRuntimeSpec.create(rules, listOf(roster.first(), RecruitSpec(id, 1, 0, RecruitRole.RANGED))).requireValid()
            }
        }
        InvasionRuntimeSpec.create(rules, listOf(roster.first(), RecruitSpec("optional_mod:valid/actor", 1, 0, RecruitRole.RANGED))).requireValid()
        assertFailsWith<IllegalArgumentException> { DirectorFrame(0, liveCampaignMobs = -1) }
        assertFailsWith<IllegalArgumentException> { DirectorFrame(0, secondSpawnCount = -1) }
    }

    @Test fun `forced assault takes priority over an overdue scout for the same player`() {
        val snapshot = DirectorSnapshot(worldSeed = 13, tracks = linkedMapOf("player" to PlayerPressureTrack(
            "player", eligibleTicks = 2_000L, nextScoutEligibleTick = 10L, nextAssaultEligibleTick = 8_000L)))
        val engine = InvasionDirector.restore(snapshot, fixedSpec())
        engine.transition(DirectorFrame(0, commands = listOf(DirectorCommand.Force("player", EncounterKind.ASSAULT, intensity = 3))))
        val loaded = InvasionDirector.restore(engine.snapshot(), fixedSpec())
        loaded.transition(playerFrame(0))
        val track = track(loaded)
        val invasion = assertNotNull(track.invasion)
        assertEquals(EncounterKind.ASSAULT, invasion.kind)
        assertEquals(3, invasion.intensity)
        assertEquals(10L, track.nextScoutEligibleTick)
        assertNull(track.forcedNextEncounter)
    }

    @Test fun `assault warning is tied to arrival and uses three progress-gated waves`() {
        val engine = InvasionDirector.create(3, fixedSpec())
        val forced = engine.transition(DirectorFrame(0, commands = listOf(DirectorCommand.Force("player", EncounterKind.ASSAULT))))
        assertTrue(forced.events.any { it.type == "forced" })
        val dispatched = engine.transition(playerFrame(0))
        assertTrue(dispatched.effects.none { it.kind == EffectKind.WARN },
            "An assault with no known route must not warn and then stall indefinitely")
        val arrived = engine.transition(playerFrame(19, routes = fixtureRoutes(engine)))
        assertTrue(arrived.effects.any { it.kind == EffectKind.WARN })
        assertTrue(arrived.effects.none { it.kind == EffectKind.MATERIALIZE })
        acknowledge(engine, arrived)
        val first = engine.transition(playerFrame(rules.assaultWarningSurfaceTicks))
        assertTrue(first.effects.any { it.kind == EffectKind.MATERIALIZE && it.announceWave })
        acknowledge(engine, first)
        drainWave(engine)
        var invasion = track(engine).invasion!!
        assertEquals(0, invasion.currentWave)
        val half = ceil(invasion.waves[0].members.size / 2.0).toInt()
        engine.transition(playerFrame(0, defeats = invasion.waves[0].members.take(half).map {
            MemberDefeatObservation(invasion.invasionId, it.memberId)
        }))
        engine.transition(playerFrame(1))
        invasion = track(engine).invasion!!
        assertEquals(1, invasion.currentWave)
        engine.transition(playerFrame(0, routes = fixtureRoutes(engine)))
        drainWave(engine)
        engine.transition(playerFrame(50))
        assertEquals(2, track(engine).invasion!!.currentWave)
    }

    @Test fun `grouped assault warns every participant at the full lead and cannot arrive early`() {
        val warningRules = rules.copy(
            scoutWindowMinTicks = 10_000, scoutWindowMaxTicks = 10_000,
            assaultWindowMinTicks = 1_000, assaultWindowMaxTicks = 1_000,
            assaultWarningSurfaceTicks = 20,
        )
        val engine = InvasionDirector.create(31, InvasionRuntimeSpec.create(warningRules, roster))
        val players = listOf(observation("a", 0), observation("b", 20))
        engine.transition(DirectorFrame(0, players = players))
        engine.transition(DirectorFrame(979, players = players,
            strategicRoutes = fixtureRoutes(engine, "a")))
        val beforeWarning = engine.snapshot().pendingEffects.values
        assertTrue(beforeWarning.none { it.kind == EffectKind.WARN || it.kind == EffectKind.MATERIALIZE })

        val warned = engine.transition(DirectorFrame(1, players = players))
        val warning = warned.effects.single { it.kind == EffectKind.WARN }
        assertEquals(listOf("a", "b"), warning.participantPlayerIds)
        assertTrue(warned.effects.none { it.kind == EffectKind.MATERIALIZE },
            "The warning must precede arrival by the configured 20 eligible ticks")
        acknowledge(engine, warned)

        val stillApproaching = engine.transition(DirectorFrame(19, players = players))
        assertTrue(stillApproaching.effects.none { it.kind == EffectKind.MATERIALIZE })
        val arrival = engine.transition(DirectorFrame(1, players = players))
        assertTrue(arrival.effects.any { it.kind == EffectKind.MATERIALIZE })
    }

    @Test fun `long playtime and old negative offsets never raise a first assault`() {
        for (old in listOf(0, -2)) {
            val snapshot = DirectorSnapshot(worldSeed = 4, tracks = linkedMapOf("player" to
                PlayerPressureTrack("player", eligibleTicks = 720_000, assaultIntensity = old)))
            val engine = InvasionDirector.restore(Json.decodeFromString(Json.encodeToString(snapshot)), spec)
            engine.transition(playerFrame(0).copy(commands = listOf(DirectorCommand.Force("player", EncounterKind.ASSAULT))))
            assertEquals(0, track(engine).assaultIntensity)
            assertEquals(0, track(engine).invasion!!.intensity)
            assertEquals(16, track(engine).invasion!!.waves.first().members.size)
        }
    }

    @Test fun `lowest tier sets group strength and only actual fighters advance once across reload`() {
        val tiers = linkedMapOf("a" to 4, "b" to 0, "c" to 2, "d" to 5)
        val engine = InvasionDirector.restore(DirectorSnapshot(worldSeed = 4, tracks = tiers.mapValuesTo(linkedMapOf()) {
            PlayerPressureTrack(it.key, assaultIntensity = it.value)
        }), spec)
        engine.transition(DirectorFrame(0, tiers.keys.map { observation(it) },
            commands = tiers.keys.map { DirectorCommand.Force(it, EncounterKind.ASSAULT) }))
        val snapshot = engine.snapshot()
        val group = snapshot.invasionFor("a")!!
        assertEquals(0, group.intensity)
        assertEquals(EncounterPolicy.memberCount(EncounterKind.ASSAULT, 0, tiers.size, rules), group.waves.first().members.size)
        // Model all three delivered waves just before the final defeat frame.
        group.phase = InvasionPhase.ACTIVE
        group.waves.forEach { it.materializedMembers = it.members.size; it.queuedMembers = it.members.size }
        val fighting = InvasionDirector.restore(snapshot, spec)
        fighting.transition(DirectorFrame(0, combat = listOf("a", "a", "b", "d", "outsider").map {
            CombatObservation(group.invasionId, it)
        }))
        assertTrue(group.combatantIds.isEmpty(), "A restored director must not mutate its input")
        val reloaded = InvasionDirector.restore(Json.decodeFromString(Json.encodeToString(fighting.snapshot())), spec)
        val clear = DirectorFrame(0, memberDefeats = group.members.map { MemberDefeatObservation(group.invasionId, it.memberId) })
        repeat(2) { reloaded.transition(clear) }
        assertEquals(listOf(5, 1, 2, 5), tiers.keys.map { track(reloaded, it).assaultIntensity })
        assertFalse("outsider" in reloaded.snapshot().tracks)
    }

    @Test fun `scout combat and victory leave the assault tier unchanged`() {
        val engine = InvasionDirector.restore(DirectorSnapshot(worldSeed = 7, tracks = linkedMapOf(
            "player" to PlayerPressureTrack("player", assaultIntensity = 3))), spec)
        engine.transition(playerFrame(0).copy(commands = listOf(DirectorCommand.Force("player", EncounterKind.SCOUT, expediteTravel = true))))
        drainWave(engine)
        val scout = track(engine).invasion!!
        assertEquals(3, scout.intensity)
        assertTrue(scout.waves.single().materializedMembers > 0)
        engine.transition(DirectorFrame(0, combat = listOf(CombatObservation(scout.invasionId, "player")),
            memberDefeats = scout.members.map { MemberDefeatObservation(scout.invasionId, it.memberId) }))
        assertNull(track(engine).invasion)
        assertEquals(3, track(engine).assaultIntensity)
    }

    @Test fun `group scaling shares one encounter and exact provisional sizes`() {
        assertEquals(listOf(3, 3, 4, 4, 5, 6), (0..5).map {
            EncounterPolicy.memberCount(EncounterKind.SCOUT, it, 1, InvasionRules())
        })
        assertEquals(listOf(16, 17, 19, 20, 22, 24), (0..5).map {
            EncounterPolicy.memberCount(EncounterKind.ASSAULT, it, 1, InvasionRules())
        })
        assertEquals(36, EncounterPolicy.memberCount(EncounterKind.ASSAULT, 5, 2, InvasionRules()))
        assertEquals(48, EncounterPolicy.memberCount(EncounterKind.ASSAULT, 5, 4, InvasionRules()))
        val engine = InvasionDirector.create(4, fixedSpec())
        engine.transition(DirectorFrame(0, commands = listOf(
            DirectorCommand.Force("a", EncounterKind.ASSAULT), DirectorCommand.Force("b", EncounterKind.ASSAULT),
        )))
        engine.transition(DirectorFrame(0, players = listOf(observation("a", 0), observation("b", 20))))
        val primaries = engine.snapshot().tracks.values.mapNotNull(PlayerPressureTrack::invasion)
        assertEquals(1, primaries.size)
        assertEquals(listOf("a", "b"), primaries.single().participantPlayerIds)
        assertEquals(24, primaries.single().waves.first().members.size)
    }

    @Test fun `wave rosters obey roles budgets optional eligibility and elite rules`() {
        for (seed in 0L..1_023L) {
            val id = "assault:test:$seed"
            for (intensity in 0..5) for (wave in 0..2) {
                val size = EncounterPolicy.memberCount(EncounterKind.ASSAULT, intensity, 1, rules)
                val plan = RosterPlanner.planWave(roster, EncounterKind.ASSAULT, intensity, wave, size, id, seed)
                assertEquals(EncounterPolicy.waveBudget(size, intensity, wave), plan.budget)
                assertTrue(plan.members.sumOf(MemberPlan::cost) <= plan.budget)
                val chosen = plan.members.map { member -> roster.first { it.entityId == member.recruitId } }
                assertTrue(chosen.count { it.role == RecruitRole.SUPPORT } <= 1)
                assertTrue(chosen.count { it.role == RecruitRole.ELITE } <= 1)
                if (wave == 0) assertTrue(chosen.all { it.role in setOf(RecruitRole.LINE, RecruitRole.RANGED) })
                if (wave == 2 && intensity >= 3) assertTrue(chosen.any { it.role == RecruitRole.ELITE })
                if (intensity < 5) assertTrue(chosen.none { it.entityId == "minecraft:ravager" })
            }
        }
        val fallback = roster.filterNot(RecruitSpec::optional)
        val plan = RosterPlanner.planWave(fallback, EncounterKind.ASSAULT, 5, 2, 12, "fallback", 9)
        assertEquals(12, plan.members.size)
        roster.filter(RecruitSpec::optional).forEach { missing ->
            assertEquals(8, RosterPlanner.planWave(roster - missing, EncounterKind.ASSAULT, 0, 0, 8,
                "missing:${missing.entityId}", 1).members.size)
        }
    }

    @Test fun `packet caps low-health spacing global allowance and round-robin are hard`() {
        val engine = InvasionDirector.create(5, fixedSpec())
        engine.transition(DirectorFrame(0, commands = listOf(
            DirectorCommand.Force("a", EncounterKind.ASSAULT), DirectorCommand.Force("b", EncounterKind.ASSAULT),
        )))
        val far = listOf(observation("a", 0, low = true), observation("b", 100))
        var transition = engine.transition(DirectorFrame(0, players = far))
        acknowledge(engine, transition)
        transition = engine.transition(DirectorFrame(20, players = far,
            strategicRoutes = fixtureRoutes(engine, "a", "b"), liveCampaignMobs = 90, secondSpawnCount = 20))
        assertTrue(transition.effects.filter { it.kind == EffectKind.MATERIALIZE }.sumOf { it.members.size } <= 4)
        acknowledge(engine, transition)
        val served = mutableSetOf<String>()
        repeat(4) {
            transition = engine.transition(DirectorFrame(60, players = far, strategicRoutes = fixtureRoutes(engine, "a", "b")))
            transition.effects.filter { it.kind == EffectKind.MATERIALIZE }.forEach {
                assertTrue(it.members.size <= 6)
                assertTrue(it.members.count { member -> roster.first { recruit -> recruit.entityId == member.recruitId }.role == RecruitRole.ELITE } <= 1)
                served += it.playerId
            }
            acknowledge(engine, transition)
        }
        assertEquals(setOf("a", "b"), served)
        assertTrue(track(engine, "a").invasion!!.nextPacketTick >= engine.snapshot().tick)
    }

    @Test fun `successive packets share the same proven anchor without another route observation`() {
        val engine = InvasionDirector.create(51, fixedSpec())
        engine.transition(DirectorFrame(0, commands = listOf(
            DirectorCommand.Force("player", EncounterKind.ASSAULT, intensity = 5),
        )))
        engine.transition(playerFrame(0))
        val warning = engine.transition(playerFrame(20, routes = fixtureRoutes(engine)))
        assertEquals(EffectKind.WARN, warning.effects.single().kind)
        acknowledge(engine, warning)
        val first = engine.transition(playerFrame(rules.assaultWarningSurfaceTicks))
        val firstPacket = first.effects.single { it.kind == EffectKind.MATERIALIZE }
        assertNotNull(firstPacket.anchor)
        assertNull(track(engine).invasion!!.validatedAnchor)
        acknowledge(engine, first)
        assertEquals(firstPacket.anchor, track(engine).invasion!!.validatedAnchor)

        val second = engine.transition(playerFrame(20))
        val secondPacket = second.effects.single { it.kind == EffectKind.MATERIALIZE }
        assertEquals(firstPacket.anchor, secondPacket.anchor)
        assertTrue(firstPacket.members.intersect(secondPacket.members.toSet()).isEmpty())
    }

    @Test fun `forced intensity is exact bounded and consumed by one encounter`() {
        val engine = InvasionDirector.create(52, fixedSpec())
        engine.transition(DirectorFrame(0, commands = listOf(
            DirectorCommand.Force("player", EncounterKind.ASSAULT, intensity = 5),
        )))
        engine.transition(playerFrame(0))
        val invasion = track(engine).invasion!!
        assertEquals(5, invasion.intensity)
        assertEquals(24, invasion.waves.first().members.size)
        assertNull(track(engine).forcedIntensity)

        assertFailsWith<IllegalArgumentException> {
            engine.transition(DirectorFrame(0, commands = listOf(
                DirectorCommand.Force("other", EncounterKind.SCOUT, intensity = 6),
            )))
        }
    }

    @Test fun `only final death retires the encounter and applies death grace`() {
        val engine = InvasionDirector.create(6, fixedSpec())
        engine.transition(DirectorFrame(0, commands = listOf(DirectorCommand.Force("player", EncounterKind.ASSAULT))))
        acknowledge(engine, engine.transition(playerFrame(0)))
        acknowledge(engine, engine.transition(playerFrame(20, routes = fixtureRoutes(engine))))
        engine.transition(playerFrame(rules.assaultWarningSurfaceTicks))
        assertTrue(engine.snapshot().pendingEffects.values.any { it.kind == EffectKind.MATERIALIZE })
        val injured = engine.transition(DirectorFrame(0, players = listOf(observation("player", low = true))))
        assertTrue(injured.effects.none { it.kind == EffectKind.RETIRE })
        assertNotNull(track(engine).invasion)
        val death = DirectorFrame(0, players = listOf(observation("player", low = true)),
            targetDeaths = listOf(TargetDeathObservation("player")))
        val pending = engine.transition(death)
        assertTrue(pending.effects.any { it.kind == EffectKind.MATERIALIZE })
        assertTrue(pending.effects.none { it.kind == EffectKind.RETIRE })
        acknowledge(engine, pending)
        val loss = engine.transition(death)
        assertTrue(loss.effects.none { it.kind == EffectKind.MATERIALIZE })
        val retire = engine.transition(DirectorFrame(600))
        assertEquals(EffectKind.RETIRE, retire.effects.single().kind)
        acknowledge(engine, retire)
        val track = track(engine)
        assertNull(track.invasion)
        assertEquals(0, track.assaultIntensity, "Losses at zero cannot create a difficulty debt")
        assertTrue(track.nextAssaultEligibleTick >= track.eligibleTicks + 250)
    }

    @Test fun `first participant death leaves only survivors for 600 ticks across reload`() {
        val spec = fixedSpec()
        val engine = InvasionDirector.restore(DirectorSnapshot(worldSeed = 61, tracks = linkedMapOf(
            "player" to PlayerPressureTrack("player", assaultIntensity = 3),
            "second" to PlayerPressureTrack("second", assaultIntensity = 2))), spec)
        val players = listOf(observation("player"), observation("second", 5))
        engine.transition(DirectorFrame(0, players, commands = listOf(DirectorCommand.Force("player", EncounterKind.ASSAULT))))
        acknowledge(engine, engine.transition(DirectorFrame(20, players, strategicRoutes = fixtureRoutes(engine))))
        acknowledge(engine, engine.transition(DirectorFrame(rules.assaultWarningSurfaceTicks, players)))
        val active = track(engine).invasion!!
        assertEquals(InvasionPhase.ACTIVE, active.phase)
        assertTrue("second" in active.participantPlayerIds)
        val death = engine.transition(DirectorFrame(0, players, targetDeaths = listOf(TargetDeathObservation("second"))))
        assertTrue(death.effects.none { it.invasionId == active.invasionId })
        assertTrue(engine.transition(DirectorFrame(300, players)).effects.none { it.invasionId == active.invasionId })
        val resumed = InvasionDirector.restore(engine.snapshot(), spec)
        val late = resumed.transition(DirectorFrame(299, targetDeaths = listOf(TargetDeathObservation("player"))))
        assertTrue(late.effects.none { it.invasionId == active.invasionId })
        val end = resumed.transition(DirectorFrame(1))
        assertEquals(EffectKind.RETIRE, end.effects.single { it.invasionId == active.invasionId }.kind)
        acknowledge(resumed, end)
        assertNull(track(resumed).invasion)
        assertEquals(3, track(resumed).assaultIntensity, "The idle owner did not fight")
        assertEquals(1, track(resumed, "second").assaultIntensity)
    }

    @Test fun `assault intent and active clock suspend while target is unavailable then resume`() {
        val engine = InvasionDirector.create(61, fixedSpec())
        engine.transition(DirectorFrame(0, commands = listOf(
            DirectorCommand.Force("player", EncounterKind.ASSAULT),
        )))
        engine.transition(playerFrame(0))
        acknowledge(engine, engine.transition(playerFrame(20, routes = fixtureRoutes(engine))))
        val arrival = engine.transition(playerFrame(rules.assaultWarningSurfaceTicks))
        assertTrue(arrival.effects.any { it.kind == EffectKind.MATERIALIZE })
        acknowledge(engine, arrival)

        val active = track(engine).invasion!!
        assertEquals(InvasionPhase.ACTIVE, active.phase)
        val invasionId = active.invasionId
        val activeTicks = active.activeTicks
        val unavailable = engine.transition(DirectorFrame(80, players = listOf(
            PlayerObservation("player", eligible = true, surfaceEligible = true, physicallyAvailable = false,
                position = BlockPoint("minecraft:overworld", 0, 64, 0)),
        )))

        assertEquals(invasionId, track(engine).invasion?.invasionId)
        assertTrue(track(engine).invasion!!.targetUnavailableTicks >= rules.targetUnavailableTicks)
        assertEquals(activeTicks, track(engine).invasion!!.activeTicks,
            "An unavailable target suspends the assault clock")
        assertTrue(unavailable.effects.none { it.kind == EffectKind.RETIRE || it.kind == EffectKind.MATERIALIZE })

        engine.transition(playerFrame(1, routes = fixtureRoutes(engine)))
        val resumed = track(engine).invasion!!
        assertEquals(invasionId, resumed.invasionId)
        assertEquals(0L, resumed.targetUnavailableTicks)
        assertEquals(activeTicks + 1, resumed.activeTicks)
        assertEquals(InvasionPhase.ACTIVE, resumed.phase)
    }

    @Test fun `packet scatter may not admit a one-way drop even on otherwise valid terrain`() {
        val anchor = Point(0, 3, 0)
        val pit = Point(1, 1, 0)
        val step = Point(2, 2, 0)
        val floors = setOf(anchor.offset(dy = -1), pit.offset(dy = -1), step.offset(dy = -1))
        val reachability = VirtualReachability(anchor, Bounds(0..2, 0..5, 0..0), { false }, { 0 }, 1, terrain = { point ->
            if (point in floors) Cell.SUPPORT else Cell.CLEAR
        })
        assertTrue(reachability.allowsWalk(anchor, pit))
        assertFalse(reachability.allowsRoundTrip(anchor, pit))
        assertTrue(reachability.allowsRoundTrip(pit, step))
    }

    @Test fun `a partial or missing route cannot offer a spawn on the near side`() {
        val start = Point(10, 1, 0)
        val goal = Point(0, 1, 0)
        val bounds = Bounds(-1..11, -2..8, -1..1)
        fun probe(blocked: (Point) -> Cell?) = route(start, goal, bounds, 2_000) { p ->
            blocked(p) ?: corridor(p, 0..10, 0..0)
        }
        val (open, witness) = probe { null }
        assertEquals(Result.Reachable(goal), open)
        assertEquals(start, witness.first())
        assertEquals(goal, witness.last())
        assertEquals(Point(4, 1, 0), VirtualReachability.spawnPoint(witness, 2..4) { true })
        val (missing, partial) = probe { if (it.x == 2 && it.z == 0) Cell.UNKNOWN else null }
        assertEquals(Result.Unknown(VirtualReachability.UnknownReason.TERRAIN_OR_BOUNDARY), missing)
        assertNull(VirtualReachability.spawnPoint(partial, 2..4) { true })
    }

    @Test fun `strategic routing starts at its actual origin and does not cross walls or cliffs`() {
        val start = Point(10, 1, 0)
        val goal = Point(0, 1, 0)
        val bounds = Bounds(-1..11, -2..8, -1..1)
        fun probe(obstructed: (Point) -> Boolean) = route(start, goal, bounds, 2_000) { p ->
            if (obstructed(p)) Cell.OBSTACLE else corridor(p, 0..10, 0..0)
        }
        assertEquals(Result.Reachable(goal), probe { false }.first)
        assertEquals(Result.Unreachable, probe { it.x == 1 }.first)
        assertEquals(Result.Unreachable, probe { it.x == 1 && it.y <= 6 }.first)
        assertEquals(Result.Unreachable, probe { it.y == 1 }.first)
        val budgetLimited = route(start, goal, bounds, 2) { corridor(it, 0..10, 0..0) }
        assertEquals(Result.Unknown(VirtualReachability.UnknownReason.SEARCH_BUDGET), budgetLimited.first)
        assertTrue(budgetLimited.second.isEmpty(), "A partial route is never a valid spawn witness")
    }

    @Test fun `failed exact approach is excluded and next eligible spot on the witness is deterministic`() {
        val start = Point(10, 1, 0)
        val goal = Point(0, 1, 0)
        val (result, witness) = route(start, goal, Bounds(-1..11, -2..8, -1..1), 2_000) {
            corridor(it, 0..10, 0..0)
        }
        assertEquals(Result.Reachable(goal), result)
        val failed = assertNotNull(VirtualReachability.spawnPoint(witness, 2..4) { true })
        val alternate = assertNotNull(VirtualReachability.spawnPoint(witness, 2..4) { it != failed })
        assertEquals(Point(3, 1, 0), alternate)
        assertEquals(alternate, VirtualReachability.spawnPoint(witness, 2..4) { it != failed })
        assertNull(VirtualReachability.spawnPoint(witness, 2..4) { false })
    }

    @Test fun `failed materialization immediately retries a different proven route`() {
        val travelRules = rules.copy(
            strategicOriginMinimumBlocks = 5, strategicOriginMaximumBlocks = 6,
            scoutStrategicMilliBlocksPerTick = 1_000,
        )
        val engine = InvasionDirector.create(79, InvasionRuntimeSpec.create(travelRules, roster))
        engine.transition(DirectorFrame(0, commands = listOf(
            DirectorCommand.Force("player", EncounterKind.SCOUT, expediteTravel = true),
        )))
        engine.transition(playerFrame(0))
        var invasion = track(engine).invasion!!
        val firstRoute = (6 downTo 4).map { BlockPoint("minecraft:overworld", it, 64, 0) }
        val first = engine.transition(DirectorFrame(0, players = listOf(observation("player")), strategicRoutes = listOf(
            StrategicRouteObservation("player", invasion.invasionId, invasion.routeTarget!!, 10, firstRoute),
        )))
        val failedEffect = first.effects.single { it.kind == EffectKind.MATERIALIZE }
        assertEquals(firstRoute.last(), failedEffect.anchor)
        engine.transition(DirectorFrame(0, effectResults = listOf(EffectResult(failedEffect.effectId, false))))
        invasion = track(engine).invasion!!
        assertEquals(firstRoute.last(), invasion.usedAnchors.single())
        assertNull(invasion.validatedAnchor)
        assertEquals(InvasionPhase.APPROACHING, invasion.phase)

        val alternateRoute = (6 downTo 4).map { BlockPoint("minecraft:overworld", it, 64, 4) }
        val retry = engine.transition(DirectorFrame(travelRules.normalPacketSpacingTicks,
            players = listOf(observation("player")), strategicRoutes = listOf(
            StrategicRouteObservation("player", invasion.invasionId, invasion.routeTarget!!, 10, alternateRoute),
        )))
        val retryEffect = retry.effects.single { it.kind == EffectKind.MATERIALIZE }
        assertNull(track(engine).invasion!!.validatedAnchor)
        assertEquals(alternateRoute.last(), retryEffect.anchor)
        assertEquals(2, track(engine).invasion!!.usedAnchors.size)
    }

    @Test fun `immaterial travel uses fixed point speed and cadence remains an arrival window`() {
        val travelRules = rules.copy(
            strategicOriginMinimumBlocks = 5, strategicOriginMaximumBlocks = 6,
            scoutStrategicMilliBlocksPerTick = 1_000,
        )
        val engine = InvasionDirector.create(77, InvasionRuntimeSpec.create(travelRules, roster))
        engine.transition(playerFrame(94))
        val invasion = track(engine).invasion!!
        assertEquals(100, invasion.scheduledArrivalEligibleTick)
        val points = (6 downTo 4).map { BlockPoint("minecraft:overworld", it, 64, 0) }
        engine.transition(DirectorFrame(0, players = listOf(observation("player")), strategicRoutes = listOf(
            StrategicRouteObservation("player", invasion.invasionId, invasion.routeTarget!!, 4, points),
        )))
        val journeyOrigin = track(engine).invasion!!.strategicOrigin
        val progressBefore = track(engine).invasion!!.strategicTravelMilliBlocks
        engine.transition(playerFrame(2))
        val travelling = track(engine).invasion!!
        assertEquals(progressBefore + 2_000, travelling.strategicTravelMilliBlocks)
        assertTrue(travelling.strategicPosition != journeyOrigin)
        assertEquals(InvasionPhase.APPROACHING, travelling.phase,
            "An early route arrival must wait for the authored encounter cadence")
        val arrival = engine.transition(playerFrame(4))
        assertTrue(arrival.effects.any { it.kind == EffectKind.MATERIALIZE })
        assertEquals(journeyOrigin, track(engine).invasion!!.strategicOrigin)
    }

    @Test fun `expedited admin encounters still require a known route and preserve its distant origin`() {
        val travelRules = rules.copy(
            strategicOriginMinimumBlocks = 5, strategicOriginMaximumBlocks = 6,
            scoutStrategicMilliBlocksPerTick = 1_000,
        )
        val engine = InvasionDirector.create(78, InvasionRuntimeSpec.create(travelRules, roster))
        engine.transition(DirectorFrame(0, commands = listOf(
            DirectorCommand.Force("player", EncounterKind.SCOUT, expediteTravel = true),
        )))
        engine.transition(playerFrame(0))
        val invasion = track(engine).invasion!!
        val journeyOrigin = invasion.strategicOrigin

        val unknown = engine.transition(playerFrame(10))
        assertEquals(InvasionPhase.APPROACHING, track(engine).invasion!!.phase)
        assertTrue(unknown.effects.none { it.kind == EffectKind.MATERIALIZE },
            "An expedited encounter must not invent a route across unknown terrain")

        val points = (6 downTo 4).map { BlockPoint("minecraft:overworld", it, 64, 0) }
        val routed = engine.transition(DirectorFrame(0, players = listOf(observation("player")), strategicRoutes = listOf(
            StrategicRouteObservation("player", invasion.invasionId, invasion.routeTarget!!, 9, points),
        )))
        assertTrue(routed.effects.any { it.kind == EffectKind.MATERIALIZE })
        val expedited = track(engine).invasion!!
        assertEquals(journeyOrigin, expedited.strategicOrigin)
        assertEquals(expedited.strategicJourneyTotalMilliBlocks, expedited.strategicTravelMilliBlocks)
        assertEquals(points.last(), expedited.anchor)
        assertEquals(0, expedited.strategicRouteIndex)
        assertEquals(StrategicFrontier.OPEN, expedited.strategicFrontier)
    }

    @Test fun `only an unknown unestablished legacy departure is reselected and still needs proof`() {
        val spec = InvasionRuntimeSpec.create(rules, roster)
        val old = InvasionDirector.create(91, spec)
        old.transition(DirectorFrame(0, commands = listOf(DirectorCommand.Force("player", EncounterKind.ASSAULT, expediteTravel = true))))
        old.transition(playerFrame(0))
        val invasion = track(old).invasion!!
        val target = invasion.routeTarget!!
        val replacement = target.copy(x = target.x + rules.approachMaximumBlocks + 16)
        var selections = 0
        val restored = InvasionDirector.restore(old.snapshot(), spec) { _, _ -> selections++; replacement }
        fun failure(reason: String) = restored.transition(DirectorFrame(1, players = listOf(observation("player")),
            strategicRoutes = listOf(StrategicRouteObservation("player", invasion.invasionId, target, 1, emptyList(), reason))))
        failure("no_virtual_route")
        assertEquals(invasion.strategicOrigin, track(restored).invasion!!.strategicOrigin)
        assertTrue(failure("virtual_origin_unknown").effects.none { it.kind == EffectKind.MATERIALIZE })
        assertEquals(replacement, track(restored).invasion!!.strategicOrigin)
        failure("virtual_origin_unknown")
        assertEquals(1, selections)
    }

    @Test fun `completed virtual journey retires after bounded local approach failures`() {
        val timeoutRules = rules.copy(localApproachTimeoutTicks = 40)
        val engine = InvasionDirector.create(80, InvasionRuntimeSpec.create(timeoutRules, roster))
        engine.transition(DirectorFrame(0, commands = listOf(
            DirectorCommand.Force("player", EncounterKind.SCOUT, expediteTravel = true),
        )))
        engine.transition(playerFrame(0))

        val retiring = engine.transition(playerFrame(40))
        assertTrue(retiring.effects.any { it.kind == EffectKind.RETIRE })
        val invasion = track(engine).invasion!!
        assertEquals(InvasionPhase.RETIRING, invasion.phase)
        assertEquals("local_approach_timeout", invasion.lastRouteFailure)

        acknowledge(engine, retiring)
        val resolved = track(engine)
        assertNull(resolved.invasion)
        assertTrue(resolved.nextScoutEligibleTick > resolved.eligibleTicks)
    }

    @Test fun `assault route timeout suspends approach and resumes when a loaded route appears`() {
        val timeoutRules = rules.copy(
            assaultWarningSurfaceTicks = 0,
            localApproachTimeoutTicks = 40,
            strategicOriginMinimumBlocks = 5,
            strategicOriginMaximumBlocks = 6,
            assaultStrategicMilliBlocksPerTick = 1_000,
        )
        val engine = InvasionDirector.create(82, InvasionRuntimeSpec.create(timeoutRules, roster))
        engine.transition(DirectorFrame(0, commands = listOf(
            DirectorCommand.Force("player", EncounterKind.ASSAULT, expediteTravel = true),
        )))
        engine.transition(playerFrame(0))
        var invasion = track(engine).invasion!!
        val invasionId = invasion.invasionId
        engine.transition(DirectorFrame(0, players = listOf(observation("player")), strategicRoutes = listOf(
            StrategicRouteObservation("player", invasionId, invasion.routeTarget!!, 1, emptyList()),
        )))

        val timedOut = engine.transition(playerFrame(40))
        invasion = track(engine).invasion!!
        assertEquals(invasionId, invasion.invasionId)
        assertEquals(EncounterKind.ASSAULT, invasion.kind)
        assertEquals(InvasionPhase.APPROACHING, invasion.phase)
        assertEquals("local_approach_timeout", invasion.lastRouteFailure)
        assertEquals(0L, invasion.localApproachTicks, "A timeout starts a fresh bounded retry window")
        assertTrue(timedOut.effects.none { it.kind == EffectKind.RETIRE || it.kind == EffectKind.MATERIALIZE })

        val route = (6 downTo 4).map { BlockPoint("minecraft:overworld", it, 64, 0) }
        val resumed = engine.transition(DirectorFrame(0, players = listOf(observation("player")), strategicRoutes = listOf(
            StrategicRouteObservation("player", invasionId, invasion.routeTarget!!, 2, route),
        )))
        assertEquals(invasionId, track(engine).invasion!!.invasionId)
        assertEquals(InvasionPhase.READY_TO_MATERIALIZE, track(engine).invasion!!.phase)
        assertEquals("none", track(engine).invasion!!.lastRouteFailure)
        assertTrue(resumed.effects.any { it.kind == EffectKind.MATERIALIZE })
        assertTrue(resumed.effects.none { it.kind == EffectKind.RETIRE })
    }

    @Test fun `moving target replans from the fixed origin without resetting travel progress`() {
        val engine = InvasionDirector.create(81, fixedSpec())
        engine.transition(playerFrame(94))
        val before = track(engine).invasion!!
        val origin = assertNotNull(before.strategicOrigin)
        val progress = before.strategicTravelMilliBlocks

        engine.transition(DirectorFrame(0, players = listOf(observation("player", 20))))
        val moved = track(engine).invasion!!
        assertEquals(progress, moved.strategicTravelMilliBlocks)
        assertEquals(20, moved.routeTarget?.x)
        assertEquals(origin, moved.strategicOrigin)
        assertEquals("target_moved", moved.lastRouteFailure)
    }

    @Test fun `default distant origin corpus is deterministic and its routes contain stock spawn spots`() {
        val target = Point(0, 1, 0)
        fun corpus(): List<Pair<Point, Point>> {
            val byOrigin = mutableMapOf<Int, Pair<Point, Point>>()
            return (0L..1_023L).map { seed ->
                val x = Random(seed).nextInt(512, 769)
                byOrigin.getOrPut(x) {
                    val start = Point(x, 1, 0)
                    val (result, witness) = route(start, target, Bounds(-1..769, -2..8, -1..1), 2_000) {
                        corridor(it, 0..768, 0..0)
                    }
                    assertEquals(Result.Reachable(target), result)
                    assertEquals(start, witness.first())
                    assertEquals(target, witness.last())
                    start to assertNotNull(VirtualReachability.spawnPoint(witness, 48..72) { true })
                }
            }
        }
        val first = corpus()
        assertEquals(first, corpus())
        first.forEach { (start, spawn) ->
            assertTrue(start.x in 512..768)
            assertTrue(spawn.x in 48..72)
        }
    }

    @Test fun `production scale 3D terrain routes in bounded slices`() {
        val target = Point(0, 1, 0)
        val start = Point(768, 1, 0)
        lateinit var witness: List<Point>
        val elapsed = measureTimeMillis {
            val search = VirtualReachability(start, Bounds(-1..769, -2..8, -25..24),
                { it == target }, { 2 * it.lowerBoundTo(target) }, 16_384,
                { corridor(it, 0..768, -24..23) }, retainWitness = true)
            assertEquals(Result.Running, search.advance(128))
            assertEquals(128, search.expanded)
            assertEquals(Result.Reachable(target), settleRoute(search))
            witness = search.witness
        }
        assertTrue(elapsed < 2_000, "Production-scale routing took ${elapsed}ms")
        assertEquals(start, witness.first())
        assertEquals(target, witness.last())
        assertTrue(assertNotNull(VirtualReachability.spawnPoint(witness, 48..72) { true }).x in 48..72)
    }

    @Test fun `disconnected explored terrain never replaces the campaign origin`() {
        val target = Point(0, 1, 0)
        val start = Point(540, 1, 0)
        val bounds = Bounds(-1..621, -2..8, -3..409)
        fun terrain(p: Point) = if (p.x in 512..620 && p.z in 300..408) corridor(p, 512..620, 300..408)
            else corridor(p, 0..540, -2..2)
        val (result, witness) = route(start, target, bounds, 700, ::terrain)
        assertEquals(Result.Reachable(target), result)
        assertEquals(start, witness.first())
        assertTrue(assertNotNull(VirtualReachability.spawnPoint(witness, 48..72) { true }).x in 48..72)
        val (isolated, noWitness) = route(Point(540, 1, 350), target, bounds, 700, ::terrain)
        assertTrue(isolated !is Result.Reachable)
        assertTrue(noWitness.isEmpty())
    }

    private fun corridor(point: Point, xs: IntRange, zs: IntRange): Cell = when {
        point.x !in xs || point.z !in zs -> Cell.OBSTACLE
        point.y <= 0 -> Cell.SUPPORT
        else -> Cell.CLEAR
    }

    private fun route(start: Point, target: Point, bounds: Bounds, limit: Int, terrain: (Point) -> Cell): Pair<Result, List<Point>> {
        val search = VirtualReachability(start, bounds, { it == target }, { 2 * it.lowerBoundTo(target) }, limit,
            terrain, retainWitness = true)
        return settleRoute(search) to search.witness
    }

    private fun settleRoute(search: VirtualReachability): Result {
        repeat(200) { search.advance(128).let { if (it != Result.Running) return it } }
        error("bounded fixture search did not settle")
    }

    @Test fun `restore is exact schema is strict and invalid inputs fail closed`() {
        spec.requireValid()
        assertEquals(spec.revision, spec.computedRevision())
        assertFailsWith<IllegalArgumentException> { spec.copy(revision = "drift").requireValid() }
        assertFailsWith<IllegalArgumentException> { InvasionRuntimeSpec.create(rules, emptyList()).requireValid() }
        assertFailsWith<IllegalArgumentException> { InvasionRules(scoutWindowMinTicks = 2, scoutWindowMaxTicks = 1) }
        val engine = InvasionDirector.create(7, spec)
        engine.transition(playerFrame(50))
        val restored = InvasionDirector.restore(engine.snapshot(), spec)
        assertEquals(Json.encodeToString(engine.snapshot()), Json.encodeToString(restored.snapshot()))
        assertFailsWith<IllegalArgumentException> {
            InvasionDirector.restore(engine.snapshot().copy(schemaVersion = 1), spec)
        }
        engine.transition(DirectorFrame(0, commands = listOf(DirectorCommand.Reset("player"))))
        assertTrue(engine.snapshot().tracks.isEmpty())
        engine.transition(DirectorFrame(0, commands = listOf(DirectorCommand.Reset())))
    }

    private data class Timeline(val scoutDue: Long, val assaultDue: Long, val scouts: Int, val assaults: Int)

    private fun timeline(seed: Long): Timeline {
        val corpusRules = InvasionRules(
            scoutWindowMinTicks = 7_200, scoutWindowMaxTicks = 14_400,
            assaultWindowMinTicks = 72_000, assaultWindowMaxTicks = 144_000,
            assaultWarningSurfaceTicks = 0, scoutActiveTicks = 20, activeIdleTicks = 20,
            approachMinimumBlocks = 2, approachMaximumBlocks = 4,
        )
        val engine = InvasionDirector.create(seed, InvasionRuntimeSpec.create(corpusRules, roster))
        engine.transition(playerFrame(0))
        val initial = track(engine)
        val scoutDue = initial.nextScoutEligibleTick
        val assaultDue = initial.nextAssaultEligibleTick
        var scouts = 0
        var assaults = 0
        var newlyDispatched = true
        repeat(1_000) {
            val routes = if (newlyDispatched) fixtureRoutes(engine) else emptyList()
            var transition = engine.transition(playerFrame(200, routes = routes))
            newlyDispatched = transition.events.any { it.type in setOf("scout_started", "assault_dispatched") }
            scouts += transition.events.count { event -> event.type == "scout_started" }
            assaults += transition.events.count { event -> event.type == "assault_warned" }
            if (transition.effects.isNotEmpty()) {
                transition = engine.transition(playerFrame(0, results = transition.effects.map { EffectResult(it.effectId) }))
                newlyDispatched = newlyDispatched || transition.events.any { it.type in setOf("scout_started", "assault_dispatched") }
                scouts += transition.events.count { event -> event.type == "scout_started" }
                assaults += transition.events.count { event -> event.type == "assault_warned" }
            }
        }
        return Timeline(scoutDue, assaultDue, scouts, assaults)
    }

    @Test fun `unfamiliar dispatch and approach wait without consuming global eligible progression`() {
        val engine = InvasionDirector.create(1, fixedSpec())
        val stranger = observation("player").copy(regionFamiliar = false)
        engine.transition(DirectorFrame(10_000, listOf(stranger)))
        assertEquals(10_000, track(engine).eligibleTicks)
        assertNull(track(engine).invasion)
        assertTrue(engine.snapshot().regionalPresence.isEmpty()) // elapsed frame is not presence
        engine.transition(DirectorFrame(0, listOf(stranger.copy(regionFamiliar = true))))
        val initial = track(engine).invasion!!
        engine.transition(DirectorFrame(10_000, listOf(stranger)))
        val paused = track(engine).invasion!!
        assertEquals(initial.strategicTravelMilliBlocks, paused.strategicTravelMilliBlocks)
        assertEquals(initial.localApproachTicks, paused.localApproachTicks)
        assertEquals(initial.targetUnavailableTicks, paused.targetUnavailableTicks)
        assertEquals(20_000, track(engine).eligibleTicks)
        engine.transition(DirectorFrame(1, listOf(stranger.copy(regionFamiliar = true))))
        assertTrue(track(engine).invasion!!.localApproachTicks > paused.localApproachTicks)
    }

    @Test fun `active enemies keep lifetime but fresh waves and participant grouping require familiar ground`() {
        val engine = InvasionDirector.create(1, fixedSpec())
        val known = observation("player")
        val unknown = observation("other").copy(regionFamiliar = false)
        engine.transition(DirectorFrame(0, listOf(known, unknown), commands = listOf(
            DirectorCommand.Force("player", EncounterKind.ASSAULT))))
        val snapshot = engine.snapshot()
        val invasion = snapshot.tracks.getValue("player").invasion!!
        assertEquals(listOf("player"), invasion.participantPlayerIds)
        invasion.phase = InvasionPhase.ACTIVE
        invasion.anchor = known.position
        val wave = invasion.waves[0]
        wave.materializedMembers = wave.members.size
        wave.queuedMembers = wave.members.size
        wave.startedTick = snapshot.tick
        invasion.defeatedMemberIds.addAll(wave.members.take((wave.members.size + 1) / 2).map { it.memberId })
        val restored = InvasionDirector.restore(snapshot, fixedSpec())
        val transition = restored.transition(DirectorFrame(10, listOf(known.copy(regionFamiliar = false))))
        assertEquals(0, track(restored).invasion!!.currentWave)
        assertEquals(10, track(restored).invasion!!.activeTicks)
        assertEquals(InvasionPhase.ACTIVE, track(restored).invasion!!.phase)
        assertTrue(transition.effects.none { it.kind == EffectKind.MATERIALIZE })
        restored.transition(DirectorFrame(0, listOf(known)))
        assertEquals(1, track(restored).invasion!!.currentWave)
    }

    @Test fun `presence is independently persisted per player and never inferred from cadence`() {
        val engine = InvasionDirector.create(1, fixedSpec())
        val point = observation("player").position!!
        repeat(36_000) { engine.recordPresence("player", point) }
        assertTrue(engine.regionFamiliar("player", point))
        assertFalse(engine.regionFamiliar("other", point))
        val restored = InvasionDirector.restore(engine.snapshot(), fixedSpec())
        restored.transition(DirectorFrame(1_000_000)) // offline must add nothing
        assertEquals(engine.snapshot().regionalPresence, restored.snapshot().regionalPresence)
        assertTrue(restored.regionFamiliar("player", point))
    }

    private fun fixedSpec() = InvasionRuntimeSpec.create(rules, roster)
    private fun observation(id: String, x: Int = 0, low: Boolean = false) =
        PlayerObservation(id, true, true, true, BlockPoint("minecraft:overworld", x, 64, 0), low)
    private fun playerFrame(
        ticks: Long, eligible: Boolean = true, surface: Boolean = true,
        results: List<EffectResult> = emptyList(), routes: List<StrategicRouteObservation> = emptyList(),
        defeats: List<MemberDefeatObservation> = emptyList(),
    ) = DirectorFrame(ticks, listOf(PlayerObservation("player", eligible, surface, true,
        BlockPoint("minecraft:overworld", 0, 64, 0))), effectResults = results, memberDefeats = defeats,
        strategicRoutes = routes)

    private fun fixtureRoutes(engine: InvasionDirector, vararg ids: String = arrayOf("player")): List<StrategicRouteObservation> {
        val snapshot = engine.snapshot()
        return ids.mapNotNull { id ->
            val invasion = snapshot.tracks[id]?.invasion ?: return@mapNotNull null
            val target = invasion.routeTarget ?: return@mapNotNull null
            StrategicRouteObservation(id, invasion.invasionId, target, snapshot.tick,
                listOf(target.copy(x = target.x + 4)))
        }
    }
    private fun track(engine: InvasionDirector, id: String = "player") = engine.snapshot().tracks.getValue(id)

    private fun acknowledge(engine: InvasionDirector, transition: DirectorTransition) {
        if (transition.effects.isNotEmpty()) engine.transition(DirectorFrame(0,
            effectResults = transition.effects.map { EffectResult(it.effectId) }))
    }

    private fun materializeCurrent(engine: InvasionDirector) {
        val transition = engine.transition(playerFrame(0, routes = fixtureRoutes(engine)))
        acknowledge(engine, transition)
    }

    private fun drainWave(engine: InvasionDirector) {
        repeat(4) {
            val transition = engine.transition(playerFrame(20, routes = fixtureRoutes(engine)))
            acknowledge(engine, transition)
            val invasion = track(engine).invasion ?: return
            if (invasion.waves[invasion.currentWave].materializedMembers == invasion.waves[invasion.currentWave].members.size) return
        }
    }
}
