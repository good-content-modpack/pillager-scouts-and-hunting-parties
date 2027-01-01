package com.goodcontent.pillagerscouts.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class InvasionDirector private constructor(
    private val state: DirectorSnapshot,
    private val spec: InvasionRuntimeSpec,
    // Pure simulations can supply a synchronous origin. Forge awaits the terrain witness.
    private val selectDeparture: ((BlockPoint, BlockPoint) -> BlockPoint)?,
    private val debugId: String? = null,
) {
    fun transition(frame: DirectorFrame): DirectorTransition {
        require(frame.elapsedTicks >= 0L)
        val events = mutableListOf<DirectorEvent>()
        applyCommands(frame.commands, events)
        applyEffectResults(frame.effectResults, events)
        mergeStrategicRoutes(frame, events)
        state.tick += frame.elapsedTicks
        val players = frame.players.associateBy(PlayerObservation::playerId)
        players.values.sortedBy(PlayerObservation::playerId).forEach { player ->
            val track = track(player.playerId)
            if (track.nextScoutEligibleTick < 0L) schedule(track, EncounterKind.SCOUT)
            if (track.nextAssaultEligibleTick < 0L) schedule(track, EncounterKind.ASSAULT)
            if (player.eligible) track.eligibleTicks += frame.elapsedTicks
        }
        applyCombat(frame, events)
        advanceExisting(players, frame.elapsedTicks, events, frame.deploymentTriggers)
        if (debugId == null || state.tracks.values.none { it.encounterSequence > 0 }) beginDueEncounters(players, events)
        issuePackets(players, frame, events)
        val effects = state.pendingEffects.values.filter { effect ->
            effect.kind != EffectKind.MATERIALIZE || find(effect.invasionId)?.let(::warningLeadElapsed) == true
        }
        return DirectorTransition(events, effects.map(DirectorEffect::detachedCopy))
    }

    fun snapshot(): DirectorSnapshot = state.detachedCopy()
    fun snapshotTracks(): Map<String, PlayerPressureTrack> = state.snapshotTracks()

    fun hasInvasion(id: String): Boolean = find(id) != null
    fun invasionSnapshot(id: String): InvasionState? = find(id)?.detachedCopy()
    fun acceptsMaterializedEntity(id: String, memberId: String?, entityId: String): Boolean =
        find(id)?.acceptsMaterializedEntity(memberId, entityId) == true
    fun rememberMaterializedEntities(id: String, entities: Map<String, String>): Boolean =
        find(id)?.rememberMaterializedEntities(entities) == true
    fun isPillaging(id: String): Boolean = find(id)?.pillageUntilTick != null

    /** Server-thread party state, shared across packets and retained over unloads. */
    fun hunt(id: String, contact: Boolean = false): HuntingParty? {
        val invasion = find(id) ?: return null
        val hunt = invasion.hunt ?: return null
        if (contact && hunt.contactAt == null) hunt.contactAt = invasion.activeTicks
        return hunt
    }
    fun activeInvasionIdFor(playerId: String): String? = state.invasionFor(playerId)?.invasionId

    // At shutdown persist observations only: no clock advancement, route work or packet issuance.
    fun flushCombat(frame: DirectorFrame) {
        applyCombat(frame, mutableListOf())
    }

    fun recordPresence(playerId: String, position: BlockPoint, ticks: Long = 1) {
        state.regionalPresence.getOrPut(playerId) { RegionalPresence() }.record(position, ticks)
    }

    fun regionFamiliar(playerId: String, position: BlockPoint): Boolean =
        state.regionalPresence[playerId]?.familiar(position) == true

    private fun beginDueEncounters(players: Map<String, PlayerObservation>, events: MutableList<DirectorEvent>) {
        val available = players.values.filter { it.eligible && it.surfaceEligible && it.physicallyAvailable && it.regionFamiliar }
        fun candidates(kind: EncounterKind) = available.filter { player ->
            val track = track(player.playerId)
            track.invasion == null && track.joinedInvasionId == null &&
                (track.forcedNextEncounter ?: track.expediteNextEncounter)?.let { it == kind } != false &&
                track.eligibleTicks >= due(track, kind) - dispatchLead(kind)
        }.sortedWith(compareBy<PlayerObservation> { due(track(it.playerId), kind) - track(it.playerId).eligibleTicks }
            .thenBy { it.playerId })
        val kindOrder = listOf(EncounterKind.SCOUT, EncounterKind.ASSAULT).sortedBy { kind ->
            available.minOfOrNull { due(track(it.playerId), kind) } ?: Long.MAX_VALUE
        }
        for (kind in kindOrder) {
            val remaining = candidates(kind).toMutableList()
            while (remaining.isNotEmpty()) {
                val primary = remaining.removeAt(0)
                if (track(primary.playerId).invasion != null || track(primary.playerId).joinedInvasionId != null) continue
                if (kind == EncounterKind.SCOUT && participantInAssault(primary.playerId)) continue
                val group = buildList {
                    add(primary)
                    remaining.filterTo(this) { close(primary, it, spec.rules.groupRadiusBlocks) }
                }
                remaining.removeAll(group.toSet())
                beginEncounter(kind, primary, group, events)
            }
        }
    }

    private fun beginEncounter(
        kind: EncounterKind,
        primary: PlayerObservation,
        participants: List<PlayerObservation>,
        events: MutableList<DirectorEvent>,
    ) {
        val track = track(primary.playerId)
        track.encounterSequence++
        track.forcedNextEncounter = null
        val intensity = track.forcedIntensity?.also { track.forcedIntensity = null }
            ?: participants.minOf { track(it.playerId).assaultIntensity }.coerceIn(0, spec.rules.maximumIntensity)
        val id = debugId ?: "${kind.name.lowercase()}:${primary.playerId}:g${++state.campaignGeneration}"
        val requestedSize = EncounterPolicy.memberCount(kind, intensity, participants.size, spec.rules)
        val waveCount = if (kind == EncounterKind.SCOUT) 1 else spec.rules.assaultWaves
        val force = primary.position?.let { RegionalRoster.select(spec, state.worldSeed, it) }
        val waves = if (force != null) {
            (0 until waveCount).map { RegionalRoster.plan(spec, force, kind, intensity, it, requestedSize) }
        } else {
            val count = RosterPlanner.feasibleMemberCount(spec.recruits, kind, intensity, waveCount, requestedSize)
            (0 until waveCount).map { wave ->
                RosterPlanner.planWave(spec.recruits, kind, intensity, wave, count, id, state.worldSeed)
            }
        }
        val size = waves.first().members.size
        val invasion = InvasionState(
            invasionId = id, kind = kind, targetPlayerId = primary.playerId,
            participantPlayerIds = participants.map(PlayerObservation::playerId).sorted(),
            intensity = intensity, waves = waves,
            phase = InvasionPhase.APPROACHING,
            lastCombatTick = state.tick, routeTarget = primary.position,
            scheduledArrivalEligibleTick = due(track, kind),
            encounterEligibleTick = track.eligibleTicks,
            routePursuedPlayerId = primary.playerId,
            adminExpedited = track.expediteNextEncounter == kind,
        )
        initializeVirtualJourney(invasion, track)
        if (invasion.adminExpedited) track.expediteNextEncounter = null
        track.invasion = invasion
        participants.filter { it.playerId != primary.playerId }.forEach { track(it.playerId).joinedInvasionId = id }
        if (invasion.departureCandidate != null) return
        if (kind == EncounterKind.SCOUT) {
            events += event("scout_started", id, "intensity=$intensity players=${participants.size} members=$size")
        } else {
            events += event("assault_dispatched", id, "intensity=$intensity players=${participants.size} wave_size=$size")
        }
    }

    private fun advanceExisting(players: Map<String, PlayerObservation>, elapsed: Long, events: MutableList<DirectorEvent>,
                                triggers: Map<String, String>) {
        primaryTracks().forEach { track ->
            val invasion = track.invasion ?: return@forEach
            if (invasion.phase == InvasionPhase.RETIRING) return@forEach
            invasion.pillageUntilTick?.let { deadline ->
                if (state.tick >= deadline) requestRetire(track, InvasionOutcome.TARGET_DIED, events)
                return@forEach
            }
            val battleStarted = invasion.phase == InvasionPhase.ACTIVE || invasion.waves.any { it.materializedMembers > 0 }
            if (!battleStarted && invasion.deployment != null) {
                advanceDeployment(track, invasion, players, elapsed, events, triggers[invasion.invasionId])
                return@forEach
            }
            val target = chooseTarget(invasion, players, requireFamiliar = !battleStarted)
            val available = target?.let { it.eligible && it.physicallyAvailable } == true
            // Old saves stored deadlines in the owner's units. Seed the encounter clock from that
            // same coordinate before this frame's delta, then advance only once for an available party.
            val ownerDelta = if (players[track.playerId]?.eligible == true) elapsed else 0L
            invasion.encounterEligibleTick = invasion.eligibleClock(track.eligibleTicks - ownerDelta) + if (available) elapsed else 0L
            // Unfamiliar ground pauses virtual interception, not already-spawned pursuit.
            if (!battleStarted && target == null && invasion.participantPlayerIds.any { id ->
                    players[id]?.let { it.eligible && it.physicallyAvailable && !it.regionFamiliar } == true
                }) return@forEach
            invasion.targetUnavailableTicks = if (available) 0L else invasion.targetUnavailableTicks + elapsed
            // Allow short reconnects without advancing combat. Once deployed, never reserve
            // the party and mob population indefinitely for a missing target.
            if ((invasion.kind == EncounterKind.SCOUT || (battleStarted && invasion.deployment != null)) &&
                invasion.targetUnavailableTicks >= spec.rules.targetUnavailableTicks) {
                requestRetire(track, InvasionOutcome.RETIRED, events)
                return@forEach
            }
            // Assaults retain their hostile intent while no participant can be pursued.
            // Stop all per-encounter clocks and route work until a target is available again.
            if (invasion.kind == EncounterKind.ASSAULT && !available) return@forEach
            if (invasion.hunt?.withdrawing != true && invasion.deployment == null && target?.regionFamiliar == true && target.position != null &&
                ((invasion.routePursuedPlayerId ?: invasion.targetPlayerId) != target.playerId ||
                    invasion.routeTarget?.let { moved(it, target.position) } == true)) {
                invasion.routePursuedPlayerId = target.playerId
                invasion.routeTarget = target.position
                cancelPendingMaterialization(invasion)
                invasion.anchor = null
                invasion.usedAnchors.clear()
                invasion.strategicRoute.clear()
                invasion.strategicRouteIndex = 0
                invasion.localApproachTicks = 0L
                invasion.strategicFrontier = StrategicFrontier.UNKNOWN
                invasion.validatedAnchor = null
                invasion.lastRouteFailure = "target_moved"
                if (invasion.departureCandidate != null) propose(invasion, target.position)
                invasion.phase = InvasionPhase.APPROACHING
                updateVirtualPosition(invasion)
            }
            if (battleStarted && available) {
                invasion.activeTicks += elapsed
                val party = invasion.hunt
                if (party?.contactAt != null) {
                    val since = invasion.activeTicks - requireNotNull(party.contactAt)
                    if (since >= HuntingParty.BREAK_OFF) {
                        if (!party.withdrawing) {
                            party.withdrawing = true
                            cancelPendingMaterialization(invasion)
                            invasion.phase = InvasionPhase.ACTIVE // no more route searches after breaking contact
                            events += event("withdrawal", invasion.invasionId, invasion.force.name)
                        }
                        if (since >= HuntingParty.BREAK_OFF + HuntingParty.ESCAPE)
                            requestRetire(track, InvasionOutcome.CLEARED, events)
                        return@forEach
                    }
                }
                val idleFrom = invasion.lastCombatActiveTick ?: invasion.activeTicks.also { invasion.lastCombatActiveTick = it }
                val hardLimit = if (invasion.kind == EncounterKind.SCOUT) spec.rules.scoutActiveTicks else spec.rules.assaultActiveTicks
                // Before contact the search timeout still bounds an unreachable party. Once
                // contact is made, finish the short engagement and escape, even on a late sighting.
                if (party?.contactAt == null && (invasion.activeTicks >= hardLimit ||
                        invasion.activeTicks - idleFrom >= spec.rules.activeIdleTicks)) {
                    requestRetire(track, InvasionOutcome.RETIRED, events)
                    return@forEach
                }
                if (invasion.kind == EncounterKind.ASSAULT && (target?.regionFamiliar == true || invasion.ambushTarget != null))
                    advanceWave(invasion, events)
            }
            val needsDelivery = !battleStarted && invasion.warningDeliveredAtEligibleTick == null &&
                state.pendingEffects.values.none { it.invasionId == invasion.invasionId && it.kind == EffectKind.WARN }
            if (invasion.kind == EncounterKind.ASSAULT && needsDelivery &&
                shouldWarn(track, invasion) && target?.surfaceEligible == true && available) {
                publish(DirectorEffect("", EffectKind.WARN, invasion.targetPlayerId, invasion.invasionId, invasion.kind,
                    participantPlayerIds = invasion.participantPlayerIds, abbreviatedWarning = invasion.adminExpedited))
                invasion.warningIssued = true
                events += event("assault_warned", invasion.invasionId)
            }
            when (invasion.phase) {
                InvasionPhase.WARNED -> invasion.phase = InvasionPhase.APPROACHING
                InvasionPhase.APPROACHING, InvasionPhase.READY_TO_MATERIALIZE ->
                    if (target?.surfaceEligible == true && available) {
                        advanceStrategic(track, invasion, elapsed, events)
                        if (invasion.phase == InvasionPhase.APPROACHING && virtualJourneyComplete(invasion)
                            && invasion.eligibleClock(track.eligibleTicks) >= invasion.scheduledArrivalEligibleTick) {
                            invasion.localApproachTicks += elapsed
                            if (invasion.localApproachTicks >= spec.rules.localApproachTimeoutTicks) {
                                invasion.lastRouteFailure = "local_approach_timeout"
                                if (invasion.kind == EncounterKind.SCOUT) {
                                    requestRetire(track, InvasionOutcome.RETIRED, events)
                                } else {
                                    // Keep assault intent alive and make the missing local route
                                    // eligible for another loaded-terrain search.
                                    invasion.localApproachTicks = 0L
                                    invasion.strategicRoute.clear()
                                    invasion.strategicRouteIndex = 0
                                    invasion.strategicFrontier = StrategicFrontier.UNKNOWN
                                    invasion.anchor = null
                                    invasion.validatedAnchor = null
                                }
                            }
                        }
                    }
                InvasionPhase.ACTIVE, InvasionPhase.RETIRING -> Unit
            }
        }
    }

    /** Travel uses server ticks, not player availability. ACK-only frames must never clear a trigger. */
    private fun advanceDeployment(track: PlayerPressureTrack, invasion: InvasionState,
                                  players: Map<String, PlayerObservation>, elapsed: Long,
                                  events: MutableList<DirectorEvent>, trigger: String?) {
        if (elapsed == 0L && players.isEmpty()) return
        val site = requireNotNull(invasion.deployment)
        val now = invasion.eligibleClock(track.eligibleTicks - if (players[track.playerId]?.eligible == true) elapsed else 0) + elapsed
        invasion.encounterEligibleTick = now
        if (!invasion.warningIssued && shouldWarn(track, invasion)) {
            invasion.warningIssued = true
            if (invasion.participantPlayerIds.any { it in players }) {
                publish(DirectorEffect("", EffectKind.WARN, invasion.targetPlayerId, invasion.invasionId, invasion.kind,
                    anchor = site, participantPlayerIds = invasion.participantPlayerIds, abbreviatedWarning = invasion.adminExpedited))
                events += event("assault_warned", invasion.invasionId)
            }
        }
        if (invasion.phase == InvasionPhase.APPROACHING) advanceStrategic(track, invasion, elapsed, events)
        if (now < invasion.scheduledArrivalEligibleTick || !virtualJourneyComplete(invasion)) return
        val arrived = invasion.waitingSince ?: state.tick.also { invasion.waitingSince = it }
        if (state.tick - arrived >= 3 * 24_000L) {
            requestRetire(track, InvasionOutcome.RETIRED, events)
            return
        }
        val next = trigger?.let(players::get)?.takeIf { player ->
            player.eligible && player.physicallyAvailable && player.surfaceEligible &&
                player.position?.dimension == site.dimension &&
                state.invasionFor(player.playerId)?.let { it === invasion } != false
        }?.playerId
        if (next == invasion.ambushTarget) return
        if (next != null && (arrived < state.tick || next !in invasion.participantPlayerIds)) invasion.silentAmbush = true
        cancelPendingMaterialization(invasion)
        releaseGuest(invasion)
        invasion.ambushTarget = next
        if (next != null && next !in invasion.participantPlayerIds) track(next).joinedInvasionId = invasion.invasionId
        if (next != null) events += event("assault_triggered", invasion.invasionId, next)
    }

    private fun releaseGuest(invasion: InvasionState) {
        val guest = invasion.ambushTarget ?: return
        if (guest !in invasion.participantPlayerIds && state.tracks[guest]?.joinedInvasionId == invasion.invasionId)
            state.tracks[guest]?.joinedInvasionId = null
    }

    private fun advanceStrategic(
        track: PlayerPressureTrack,
        invasion: InvasionState,
        elapsed: Long,
        events: MutableList<DirectorEvent>,
    ) {
        initializeVirtualJourney(invasion, track)
        if (invasion.departureCandidate != null) return
        val speed = if (invasion.kind == EncounterKind.SCOUT) spec.rules.scoutStrategicMilliBlocksPerTick
            else spec.rules.assaultStrategicMilliBlocksPerTick
        val eligible = invasion.eligibleClock(track.eligibleTicks)
        if (invasion.adminExpedited) {
            invasion.strategicTravelMilliBlocks = invasion.strategicJourneyTotalMilliBlocks
            invasion.strategicPosition = invasion.routeTarget
            invasion.scheduledArrivalEligibleTick = eligible
        }
        if (!virtualJourneyComplete(invasion)) {
            invasion.strategicTravelMilliBlocks = minOf(
                invasion.strategicJourneyTotalMilliBlocks,
                invasion.strategicTravelMilliBlocks + elapsed * speed,
            )
            updateVirtualPosition(invasion)
        }
        if (!virtualJourneyComplete(invasion) || eligible < localSearchEligibleTick(invasion)) return
        if (invasion.strategicRoute.isEmpty() || invasion.strategicFrontier != StrategicFrontier.OPEN) return
        if (eligible < invasion.scheduledArrivalEligibleTick) return
        val anchor = invasion.strategicRoute.last()
        invasion.anchor = anchor
        if (invasion.usedAnchors.none { it.x == anchor.x && it.z == anchor.z }) invasion.usedAnchors += anchor
        invasion.phase = InvasionPhase.READY_TO_MATERIALIZE
        events += event("route_ready", invasion.invasionId,
            "${anchor.x},${anchor.y},${anchor.z} frontier=${invasion.strategicFrontier.name.lowercase()}")
    }

    private fun issuePackets(players: Map<String, PlayerObservation>, frame: DirectorFrame, events: MutableList<DirectorEvent>) {
        var capacity = minOf(
            spec.rules.maximumSpawnsPerTick,
            (spec.rules.maximumSpawnsPerSecond - frame.secondSpawnCount).coerceAtLeast(0),
            (spec.rules.globalCampaignMobCap - maxOf(frame.liveCampaignMobs, trackedLivePopulation())).coerceAtLeast(0),
        )
        if (capacity == 0) return
        val ready = primaryTracks().mapNotNull(PlayerPressureTrack::invasion).filter { invasion ->
            invasion.pillageUntilTick == null && invasion.hunt?.withdrawing != true &&
                invasion.phase in setOf(InvasionPhase.READY_TO_MATERIALIZE, InvasionPhase.ACTIVE) &&
                (invasion.deployment == null || invasion.ambushTarget != null) &&
                chooseTarget(invasion, players)?.let { it.surfaceEligible && (it.regionFamiliar || invasion.ambushTarget == it.playerId) } == true &&
                invasion.anchor != null && state.tick >= invasion.nextPacketTick && warningLeadElapsed(invasion) &&
                state.pendingEffects.values.none { it.invasionId == invasion.invasionId && it.kind == EffectKind.MATERIALIZE } &&
                invasion.waves[invasion.currentWave].queuedMembers < invasion.waves[invasion.currentWave].members.size
        }.sortedBy(InvasionState::invasionId)
        if (ready.isEmpty()) return
        rotate(ready, state.fairServiceCursor % ready.size).forEach { invasion ->
            if (capacity <= 0) return@forEach
            val wave = invasion.waves[invasion.currentWave]
            val packetLimit = minOf(capacity, 6 * invasion.participantPlayerIds.size)
            val members = wave.members.drop(wave.queuedMembers).take(packetLimit)
            if (members.isEmpty()) return@forEach
            val announceWave = wave.queuedMembers == 0
            wave.queuedMembers += members.size
            val spacing = spec.rules.normalPacketSpacingTicks * if (chooseTarget(invasion, players)?.lowHealth == true) 3L else 1L
            invasion.nextPacketTick = state.tick + spacing
            publish(DirectorEffect("", EffectKind.MATERIALIZE, invasion.ambushTarget ?: invasion.targetPlayerId, invasion.invasionId,
                invasion.kind, invasion.currentWave, invasion.anchor, members,
                if (invasion.ambushTarget == null) invasion.participantPlayerIds else listOfNotNull(invasion.ambushTarget),
                announceWave = announceWave, silentArrival = invasion.silentAmbush))
            capacity -= members.size
            events += event("packet_queued", invasion.invasionId, "wave=${invasion.currentWave} members=${members.size}")
        }
        state.fairServiceCursor = (state.fairServiceCursor + 1) % ready.size
    }

    private fun advanceWave(invasion: InvasionState, events: MutableList<DirectorEvent>) {
        val wave = invasion.waves[invasion.currentWave]
        if (wave.materializedMembers < wave.members.size || wave.startedTick < 0) return
        val defeated = wave.members.count { it.memberId in invasion.defeatedMemberIds }
        val started = wave.startedActiveTick ?: invasion.activeTicks.also { wave.startedActiveTick = it }
        val ready = defeated >= ceil(wave.members.size / 2.0).toInt() ||
            invasion.activeTicks - started >= spec.rules.waveProgressTimeoutTicks
        if (!ready) return
        if (invasion.currentWave + 1 < invasion.waves.size) {
            invasion.currentWave++
            invasion.phase = if (invasion.anchor != null) InvasionPhase.READY_TO_MATERIALIZE else InvasionPhase.APPROACHING
            events += event("wave_advanced", invasion.invasionId, "wave=${invasion.currentWave}")
        }
    }

    private fun applyEffectResults(results: List<EffectResult>, events: MutableList<DirectorEvent>) {
        results.distinctBy(EffectResult::effectId).forEach { result ->
            val effect = state.pendingEffects.remove(result.effectId) ?: return@forEach
            val track = primaryTracks().firstOrNull { it.invasion?.invasionId == effect.invasionId } ?: return@forEach
            val invasion = track.invasion ?: return@forEach
            when (effect.kind) {
                EffectKind.WARN -> {
                    if (!result.successful) {
                        if (invasion.deployment == null || invasion.waitingSince == null) publish(effect.copy(effectId = ""))
                    } else invasion.warningDeliveredAtEligibleTick = invasion.eligibleClock(track.eligibleTicks)
                }
                EffectKind.MATERIALIZE -> {
                    val wave = invasion.waves[effect.waveIndex]
                    if (result.successful) {
                        wave.materializedMembers += effect.members.size
                        invasion.validatedAnchor = effect.anchor
                        if (wave.startedTick < 0) {
                            wave.startedTick = state.tick
                            wave.startedActiveTick = invasion.activeTicks
                        }
                        invasion.phase = InvasionPhase.ACTIVE
                        recordCombatClock(invasion, resetAfterFrame = false)
                        events += event("packet_materialized", invasion.invasionId,
                            "wave=${effect.waveIndex} members=${effect.members.size}")
                    } else {
                        wave.queuedMembers = (wave.queuedMembers - effect.members.size).coerceAtLeast(wave.materializedMembers)
                        invasion.anchor = null
                        invasion.strategicRoute.clear()
                        invasion.strategicRouteIndex = 0
                        invasion.strategicFrontier = StrategicFrontier.UNKNOWN
                        invasion.validatedAnchor = null
                        invasion.phase = InvasionPhase.APPROACHING
                        invasion.lastRouteFailure = "materialization_rejected"
                        events += event("materialization_failed", invasion.invasionId)
                    }
                }
                EffectKind.RETIRE -> if (result.successful) {
                    resolve(track, invasion.pendingOutcome ?: InvasionOutcome.RETIRED, events)
                } else publish(effect.copy(effectId = ""))
            }
        }
    }

    private fun mergeStrategicRoutes(frame: DirectorFrame, events: MutableList<DirectorEvent>) {
        frame.strategicRoutes.sortedBy(StrategicRouteObservation::invasionId).forEach { observation ->
            val invasion = track(observation.playerId).invasion ?: return@forEach
            if (invasion.invasionId != observation.invasionId || invasion.phase != InvasionPhase.APPROACHING) return@forEach
            if (observation.target != invasion.routeTarget) return@forEach
            val candidate = invasion.departureCandidate
            if (candidate != null) {
                val origin = observation.provenOrigin
                val goal = observation.provenGoal
                val attempt = invasion.departureAttempt
                val frontier = attempt >= DISTANT_ATTEMPTS
                val band = departureBand(attempt, spec.rules)
                fun matches(point: BlockPoint, index: Int, center: BlockPoint) =
                    departureSites(state.worldSeed, invasion.invasionId, index, observation.target, center, spec.rules)
                        .any { withinDepartureSite(it, point) }
                fun proposed(point: BlockPoint) = matches(point, attempt, candidate) ||
                    (observation.triedAlternative && canRace(attempt) && matches(point, attempt + 1,
                        planningCenter(state.worldSeed, invasion.invasionId, attempt + 1, observation.target, spec.rules)))
                val live = chooseTarget(invasion, frame.players.associateBy(PlayerObservation::playerId))
                val site = observation.route.lastOrNull()
                // Reserve one ambush per local party area, including an already waiting party.
                // Compare both destinations and deployments: opposite approaches to the same
                // settlement must not create independent traps.
                val occupied = invasion.kind == EncounterKind.ASSAULT && site != null && goal != null &&
                    primaryTracks().any { other ->
                        val reserved = other.invasion?.deployment ?: return@any false
                        val destination = other.invasion?.routeTarget ?: return@any false
                        reserved.dimension == site.dimension && (distance(reserved, site) <= spec.rules.groupRadiusBlocks ||
                            distance(destination, goal) <= spec.rules.groupRadiusBlocks)
                    }
                if (occupied || observation.route.isEmpty() || origin == null || goal == null ||
                    !proposed(origin) || !inBand(origin, goal, band) ||
                    live?.position == null || live.playerId != invasion.routePursuedPlayerId ||
                    !live.surfaceEligible || !inBand(origin, live.position, band) ||
                    moved(goal, live.position) || abs(goal.y - live.position.y) > 8) {
                    invasion.lastRouteFailure = if (occupied) "deployment_reserved" else observation.failureReason ?: "stale_departure"
                    invasion.routeCheckedAtTick = observation.checkedAtTick
                    invasion.departureAttempt += if (observation.triedAlternative) 2 else 1
                    // Only a missing distant site opens the frontier search. A bad proof,
                    // obstacle, timeout or unreadable save is not evidence of a terrain edge.
                    val exhausted = if (frontier) invasion.departureAttempt >= TOTAL_ATTEMPTS else
                        invasion.departureAttempt >= DISTANT_ATTEMPTS && (observation.route.isNotEmpty() ||
                            observation.failureReason != "virtual_origin_unknown" || departureBand(DISTANT_ATTEMPTS, spec.rules).isEmpty())
                    if ((occupied || exhausted) && debugId == null) {
                        // No dispatch or battle outcome. Free the party so an unexplored region
                        // cannot permanently reserve participants or starve the other encounter kind.
                        for (id in invasion.participantPlayerIds) {
                            val participant = track(id)
                            participant.joinedInvasionId = null
                            val retry = participant.eligibleTicks + frame.elapsedTicks + dispatchLead(invasion.kind) +
                                12 * spec.rules.localApproachRetryTicks
                            if (invasion.kind == EncounterKind.SCOUT) participant.nextScoutEligibleTick = retry
                            else participant.nextAssaultEligibleTick = retry
                        }
                        track(observation.playerId).invasion = null
                    } else propose(invasion, observation.target)
                    return@forEach
                }
                val owner = track(observation.playerId)
                invasion.departureCandidate = null
                invasion.routeTarget = goal
                if (invasion.kind == EncounterKind.ASSAULT && debugId == null) invasion.deployment = observation.route.last()
                val speed = if (invasion.kind == EncounterKind.SCOUT) spec.rules.scoutStrategicMilliBlocksPerTick
                    else spec.rules.assaultStrategicMilliBlocksPerTick
                // The visible journey starts at the frontier, but the clock still budgets a distant march.
                val march = if (frontier) distance(candidate, observation.target) else distance(origin, goal)
                val delay = ceil(1000 * march / speed).toLong()
                val now = invasion.eligibleClock(owner.eligibleTicks) + frame.elapsedTicks
                invasion.scheduledArrivalEligibleTick = if (invasion.adminExpedited) now
                    else maxOf(invasion.scheduledArrivalEligibleTick, now + delay)
                startJourney(invasion, owner, goal, origin)
                val type = if (invasion.kind == EncounterKind.SCOUT) "scout_started" else "assault_dispatched"
                events += event(type, invasion.invasionId, "origin=$origin target=$goal")
            }
            if (invasion.deployment != null && observation.route.isNotEmpty() && observation.route.last() != invasion.deployment) {
                invasion.lastRouteFailure = "deployment_changed"
                return@forEach
            }
            invasion.strategicRoute = observation.route.toMutableList()
            invasion.strategicRouteIndex = 0
            invasion.routeCheckedAtTick = observation.checkedAtTick
            if (observation.route.isEmpty()) {
                invasion.strategicFrontier = StrategicFrontier.UNKNOWN
                invasion.lastRouteFailure = observation.failureReason ?: "no_virtual_route"
                // Recover a pre-fix, never-established random departure. Never move a known
                // but blocked origin, a campaign that already had an anchor, or a pursuing force.
                if (selectDeparture != null && observation.failureReason == "virtual_origin_unknown" && invasion.usedAnchors.isEmpty() &&
                    !invasion.warningIssued && invasion.waves.all { it.queuedMembers == 0 && it.materializedMembers == 0 }) {
                    initializeVirtualJourney(invasion, track(observation.playerId), reconsiderUnknown = true)
                }
            } else {
                invasion.strategicFrontier = StrategicFrontier.OPEN
                invasion.lastRouteFailure = "none"
            }
        }
    }

    private fun recordCombatClock(invasion: InvasionState, resetAfterFrame: Boolean) {
        invasion.lastCombatTick = state.tick
        // Observations on a normal frame are current at its end. An ACK or shutdown does not advance clocks.
        invasion.lastCombatActiveTick = if (resetAfterFrame) null else invasion.activeTicks
    }

    private fun applyCombat(frame: DirectorFrame, events: MutableList<DirectorEvent>) {
        frame.combat.forEach { observation ->
            val invasion = find(observation.invasionId) ?: return@forEach
            // Environmental damage and fights with wildlife aren't player contact.
            if (invasion.hunt != null && observation.playerId != null) hunt(invasion.invasionId, contact = true)
            recordCombatClock(invasion, resetAfterFrame = frame.elapsedTicks > 0)
            val playerId = observation.playerId ?: return@forEach
            if (invasion.kind == EncounterKind.ASSAULT && invasion.pillageUntilTick == null &&
                invasion.phase != InvasionPhase.RETIRING && invasion.waves.any { it.materializedMembers > 0 } &&
                (playerId in invasion.participantPlayerIds || playerId == invasion.ambushTarget)) {
                invasion.combatantIds += playerId
            }
        }
        frame.memberDefeats.distinctBy { it.invasionId to it.memberId }.forEach { defeat ->
            val invasion = find(defeat.invasionId) ?: return@forEach
            if (invasion.members.none { it.memberId == defeat.memberId }) return@forEach
            if (!invasion.defeatedMemberIds.add(defeat.memberId)) return@forEach
            recordCombatClock(invasion, resetAfterFrame = frame.elapsedTicks > 0)
            if (invasion.defeatedMemberIds.size == invasion.members.size) {
                primaryTracks().firstOrNull { it.invasion?.invasionId == invasion.invasionId }?.let {
                    resolve(it, if (invasion.pillageUntilTick != null) InvasionOutcome.TARGET_DIED else InvasionOutcome.CLEARED, events)
                }
            }
        }
        frame.targetDeaths.distinct().forEach { death ->
            primaryTracks().firstOrNull { track ->
                track.invasion?.let { invasion ->
                    // A planning reservation, travel delay or unacknowledged packet is not a battle.
                    val deployed = invasion.waves.any { it.materializedMembers > 0 }
                    deployed && (if (invasion.deployment != null) death.playerId == invasion.ambushTarget
                        else death.playerId in invasion.participantPlayerIds) &&
                        (death.expectedInvasionId == null || death.expectedInvasionId == invasion.invasionId)
                } == true
            }?.let {
                val invasion = it.invasion!!
                if (invasion.phase == InvasionPhase.RETIRING || invasion.pillageUntilTick != null || invasion.hunt?.withdrawing == true) return@let
                if (invasion.waves.any { it.materializedMembers > 0 }) invasion.combatantIds += death.playerId
                if (invasion.kind == EncounterKind.ASSAULT &&
                    invasion.waves.sumOf { wave -> wave.materializedMembers } > invasion.defeatedMemberIds.size) {
                    // Only existing attackers remain. Cancel unacknowledged packets and any further approach.
                    state.pendingEffects.entries.removeIf { entry -> entry.value.invasionId == invasion.invasionId }
                    invasion.phase = InvasionPhase.ACTIVE
                    invasion.pillageUntilTick = state.tick + 600L
                } else requestRetire(it, InvasionOutcome.TARGET_DIED, events)
            }
        }

    }

    private fun cancelPendingMaterialization(invasion: InvasionState) {
        state.pendingEffects.entries.removeIf { (_, effect) ->
            if (effect.invasionId != invasion.invasionId || effect.kind != EffectKind.MATERIALIZE) false
            else {
                invasion.waves.getOrNull(effect.waveIndex)?.let { wave ->
                    wave.queuedMembers = (wave.queuedMembers - effect.members.size).coerceAtLeast(wave.materializedMembers)
                }
                true
            }
        }
    }

    private fun requestRetire(track: PlayerPressureTrack, outcome: InvasionOutcome, events: MutableList<DirectorEvent>) {
        val invasion = track.invasion ?: return
        if (invasion.phase == InvasionPhase.RETIRING) return
        invasion.phase = InvasionPhase.RETIRING
        invasion.pendingOutcome = outcome
        state.pendingEffects.entries.removeIf { it.value.invasionId == invasion.invasionId }
        publish(DirectorEffect("", EffectKind.RETIRE, invasion.targetPlayerId, invasion.invasionId, invasion.kind,
            participantPlayerIds = invasion.participantPlayerIds))
        events += event("retire_requested", invasion.invasionId, outcome.name.lowercase())
    }

    private fun resolve(track: PlayerPressureTrack, outcome: InvasionOutcome, events: MutableList<DirectorEvent>) {
        val invasion = track.invasion ?: return
        releaseGuest(invasion)
        val guest = invasion.ambushTarget?.takeUnless { it in invasion.participantPlayerIds }
        // Reschedule the original opportunity, but only the visitor fought a guest ambush.
        val affected = if (guest != null && outcome != InvasionOutcome.RETIRED)
            invasion.participantPlayerIds + guest else invasion.participantPlayerIds
        affected.forEach { id ->
            val participant = track(id)
            val involved = guest == null || id == guest
            if (involved && id in invasion.combatantIds && invasion.kind == EncounterKind.ASSAULT) {
                when (outcome) {
                    InvasionOutcome.CLEARED ->
                        participant.assaultIntensity = (participant.assaultIntensity + 1).coerceAtMost(spec.rules.maximumIntensity)
                    InvasionOutcome.TARGET_DIED ->
                        participant.assaultIntensity = (participant.assaultIntensity - 1).coerceAtLeast(0)
                    InvasionOutcome.RETIRED -> Unit
                }
            }
            participant.joinedInvasionId = null
            schedule(participant, invasion.kind, if (involved && outcome == InvasionOutcome.TARGET_DIED) spec.rules.deathGraceTicks else 0)
            if (invasion.kind == EncounterKind.ASSAULT) schedule(participant, EncounterKind.SCOUT)
        }
        track.invasion = null
        state.pendingEffects.entries.removeIf { it.value.invasionId == invasion.invasionId }
        events += event("resolved", invasion.invasionId, outcome.name.lowercase())
    }

    private fun applyCommands(commands: List<DirectorCommand>, events: MutableList<DirectorEvent>) {
        commands.forEach { command ->
            when (command) {
                is DirectorCommand.Force -> track(command.playerId).let {
                    require(command.intensity == null || command.intensity in 0..spec.rules.maximumIntensity)
                    if (command.kind == EncounterKind.SCOUT) it.nextScoutEligibleTick = it.eligibleTicks
                    else it.nextAssaultEligibleTick = it.eligibleTicks
                    it.forcedNextEncounter = command.kind
                    it.expediteNextEncounter = command.kind.takeIf { command.expediteTravel }
                    it.forcedIntensity = command.intensity
                    events += event("forced", command.playerId, command.kind.name.lowercase())
                }
                is DirectorCommand.Reset -> if (command.playerId == null) {
                    state.tracks.clear()
                    state.pendingEffects.clear()
                    events += event("reset", "all")
                } else {
                    val id = state.tracks[command.playerId]?.invasion?.invasionId ?: state.tracks[command.playerId]?.joinedInvasionId
                    if (id != null) {
                        val existing = find(id)
                        existing?.let(::releaseGuest)
                        existing?.participantPlayerIds?.forEach {
                            state.tracks[it]?.joinedInvasionId = null
                            state.tracks[it]?.invasion = null
                        }
                        state.pendingEffects.entries.removeIf { it.value.invasionId == id }
                    }
                    state.tracks.remove(command.playerId)
                    events += event("reset", command.playerId)
                }
            }
        }
    }

    private fun schedule(track: PlayerPressureTrack, kind: EncounterKind, grace: Long = 0L) {
        val (min, max) = if (kind == EncounterKind.SCOUT)
            spec.rules.scoutWindowMinTicks to spec.rules.scoutWindowMaxTicks
        else spec.rules.assaultWindowMinTicks to spec.rules.assaultWindowMaxTicks
        val random = Random(stableSeed(state.worldSeed, track.playerId, track.encounterSequence, kind))
        val delay = if (min == max) min else random.nextLong(min, max + 1)
        val due = track.eligibleTicks + maxOf(grace, delay)
        if (kind == EncounterKind.SCOUT) track.nextScoutEligibleTick = due else track.nextAssaultEligibleTick = due
    }

    private fun dispatchLead(kind: EncounterKind): Long {
        val speed = if (kind == EncounterKind.SCOUT) spec.rules.scoutStrategicMilliBlocksPerTick
            else spec.rules.assaultStrategicMilliBlocksPerTick
        return (spec.rules.strategicOriginMaximumBlocks * 1_000L + speed - 1L) / speed
    }
    private fun warningLeadElapsed(invasion: InvasionState): Boolean {
        if (invasion.kind != EncounterKind.ASSAULT || invasion.adminExpedited || debugId != null ||
            invasion.waves.any { it.materializedMembers > 0 }) return true
        // Offline recipients cannot acknowledge an advance warning. Do not replay it as a new
        // warning on an ambusher's return. A delivered warning always keeps its full lead.
        val delivered = invasion.warningDeliveredAtEligibleTick ?: return invasion.deployment != null &&
            invasion.waitingSince != null && state.pendingEffects.values.none { it.invasionId == invasion.invasionId && it.kind == EffectKind.WARN }
        val now = invasion.encounterEligibleTick ?: return false
        return now - delivered >= spec.rules.assaultWarningSurfaceTicks
    }

    private fun shouldWarn(track: PlayerPressureTrack, invasion: InvasionState): Boolean {
        if (invasion.strategicRoute.isEmpty() || invasion.strategicFrontier != StrategicFrontier.OPEN) return false
        return invasion.scheduledArrivalEligibleTick - invasion.eligibleClock(track.eligibleTicks) <= spec.rules.assaultWarningSurfaceTicks
    }

    private fun distance(a: BlockPoint, b: BlockPoint) = hypot(a.x.toDouble() - b.x, a.z.toDouble() - b.z)

    private fun inBand(a: BlockPoint, b: BlockPoint, band: IntRange) = a.dimension == b.dimension &&
        distance(a, b) in band.first.toDouble()..band.last.toDouble()

    private fun propose(invasion: InvasionState, target: BlockPoint) {
        invasion.departureCandidate = planningCenter(state.worldSeed, invasion.invasionId, invasion.departureAttempt, target, spec.rules)
    }

    private fun initializeVirtualJourney(invasion: InvasionState, track: PlayerPressureTrack, reconsiderUnknown: Boolean = false) {
        if (!reconsiderUnknown && invasion.strategicJourneyTotalMilliBlocks > 0L) return
        val target = invasion.routeTarget ?: return
        if (selectDeparture == null) {
            if (invasion.departureCandidate == null) propose(invasion, target)
            return
        }
        val random = Random(stableSeed(state.worldSeed, invasion.invasionId, "virtual_origin"))
        val distance = random.nextInt(
            spec.rules.strategicOriginMinimumBlocks,
            spec.rules.strategicOriginMaximumBlocks + 1,
        )
        val angle = random.nextDouble() * Math.PI * 2.0
        val proposed = BlockPoint(
            target.dimension,
            target.x + (cos(angle) * distance).roundToInt(),
            target.y,
            target.z + (sin(angle) * distance).roundToInt(),
        )
        if (reconsiderUnknown && invasion.strategicOrigin != proposed) return
        val origin = selectDeparture.invoke(target, proposed)
        if (reconsiderUnknown && origin == proposed) return
        startJourney(invasion, track, target, origin)
    }

    private fun startJourney(invasion: InvasionState, track: PlayerPressureTrack, target: BlockPoint, origin: BlockPoint) {
        invasion.strategicOrigin = origin
        invasion.strategicPosition = origin
        invasion.strategicJourneyTotalMilliBlocks = maxOf(
            1_000L,
            (hypot((target.x - origin.x).toDouble(), (target.z - origin.z).toDouble()) * 1_000.0).roundToInt().toLong(),
        )
        val speed = if (invasion.kind == EncounterKind.SCOUT) spec.rules.scoutStrategicMilliBlocksPerTick
            else spec.rules.assaultStrategicMilliBlocksPerTick
        val remainingToLocalSearch = (localSearchEligibleTick(invasion) - invasion.eligibleClock(track.eligibleTicks)).coerceAtLeast(0L)
        invasion.strategicTravelMilliBlocks = (
            invasion.strategicJourneyTotalMilliBlocks - remainingToLocalSearch * speed
        ).coerceAtLeast(0L)
        updateVirtualPosition(invasion)
        if (remainingToLocalSearch == 0L || invasion.adminExpedited) {
            invasion.strategicTravelMilliBlocks = invasion.strategicJourneyTotalMilliBlocks
            invasion.strategicPosition = target
        }
    }

    private fun updateVirtualPosition(invasion: InvasionState) {
        val origin = invasion.strategicOrigin ?: return
        val target = invasion.routeTarget ?: return
        val total = invasion.strategicJourneyTotalMilliBlocks.coerceAtLeast(1L)
        val fraction = invasion.strategicTravelMilliBlocks.toDouble() / total.toDouble()
        invasion.strategicPosition = BlockPoint(
            target.dimension,
            (origin.x + (target.x - origin.x) * fraction).roundToInt(),
            target.y,
            (origin.z + (target.z - origin.z) * fraction).roundToInt(),
        )
    }

    private fun virtualJourneyComplete(invasion: InvasionState): Boolean =
        invasion.strategicJourneyTotalMilliBlocks > 0L &&
            invasion.strategicTravelMilliBlocks >= invasion.strategicJourneyTotalMilliBlocks

    private fun localSearchEligibleTick(invasion: InvasionState): Long =
        if (invasion.kind == EncounterKind.ASSAULT)
            (invasion.scheduledArrivalEligibleTick - spec.rules.assaultWarningSurfaceTicks).coerceAtLeast(0L)
        else invasion.scheduledArrivalEligibleTick
    private fun due(track: PlayerPressureTrack, kind: EncounterKind) =
        if (kind == EncounterKind.SCOUT) track.nextScoutEligibleTick else track.nextAssaultEligibleTick
    private fun track(id: String) = state.tracks.getOrPut(id) { PlayerPressureTrack(id) }
    private fun primaryTracks() = state.tracks.values.filter { it.invasion != null }
    private fun trackedLivePopulation() = primaryTracks().sumOf { track ->
        track.invasion!!.waves.sumOf { it.materializedMembers } - track.invasion!!.defeatedMemberIds.size
    }
    private fun find(id: String) = state.tracks.values.firstNotNullOfOrNull {
        it.invasion?.takeIf { invasion -> invasion.invasionId == id }
    }
    private fun participantInAssault(id: String) = primaryTracks().any {
        it.invasion?.kind == EncounterKind.ASSAULT && id in it.invasion!!.participantPlayerIds
    }
    private fun publish(effect: DirectorEffect) {
        val id = "effect:${++state.effectSequence}"
        state.pendingEffects[id] = effect.copy(effectId = id, force = find(effect.invasionId)?.force ?: effect.force)
    }
    private fun event(type: String, subject: String, detail: String = "") = DirectorEvent(state.tick, type, subject, detail)

    companion object {
        private val JSON = Json { encodeDefaults = true }
        fun create(worldSeed: Long, spec: InvasionRuntimeSpec) = restore(DirectorSnapshot(worldSeed = worldSeed), spec)
        internal fun debug(state: DirectorSnapshot, spec: InvasionRuntimeSpec, id: String,
                           selectDeparture: ((BlockPoint, BlockPoint) -> BlockPoint)?): InvasionDirector {
            spec.requireValid()
            return InvasionDirector(state, spec, selectDeparture, id)
        }
        fun restore(snapshot: DirectorSnapshot, spec: InvasionRuntimeSpec,
                    selectDeparture: ((BlockPoint, BlockPoint) -> BlockPoint)? = { _, proposed -> proposed }): InvasionDirector {
            spec.requireValid()
            require(snapshot.schemaVersion == DirectorSnapshot.CURRENT_SCHEMA_VERSION)
            val restored = snapshot.detachedCopy()
            restored.tracks.values.forEach { it.assaultIntensity = it.assaultIntensity.coerceIn(0, spec.rules.maximumIntensity) }
            return InvasionDirector(restored, copy(spec), selectDeparture)
        }
        private fun copy(spec: InvasionRuntimeSpec): InvasionRuntimeSpec = JSON.decodeFromString(JSON.encodeToString(spec))
        const val DISTANT_ATTEMPTS = 8
        const val TOTAL_ATTEMPTS = DISTANT_ATTEMPTS + 4

        /** Search opposite sides together, then the perpendicular pair. Independent random
         * bearings can spend the whole frontier allowance on a single disconnected shore. */
        fun planningCenter(seed: Long, id: String, attempt: Int, target: BlockPoint, rules: InvasionRules): BlockPoint {
            if (attempt < DISTANT_ATTEMPTS) return departureCandidate(seed, id, attempt, target, rules)
            val turn = (attempt - DISTANT_ATTEMPTS) % 4
            val first = departureCandidate(seed, id, attempt - turn, target, rules)
            val dx = first.x - target.x
            val dz = first.z - target.z
            return when (turn) {
                0 -> first
                1 -> target.copy(x = target.x - dx, z = target.z - dz)
                2 -> target.copy(x = target.x - dz, z = target.z + dx)
                else -> target.copy(x = target.x + dz, z = target.z - dx)
            }
        }

        fun canRace(attempt: Int) = attempt + 1 < if (attempt < DISTANT_ATTEMPTS) DISTANT_ATTEMPTS else TOTAL_ATTEMPTS

        fun departureBand(attempt: Int, rules: InvasionRules) = if (attempt < DISTANT_ATTEMPTS)
            rules.strategicOriginMinimumBlocks..rules.strategicOriginMaximumBlocks
        else maxOf(128, rules.approachMaximumBlocks + 1) until rules.strategicOriginMinimumBlocks

        /** The planner and proof consumer must agree on the same bounded set, including after a reload. */
        fun departureSites(seed: Long, id: String, attempt: Int, target: BlockPoint, center: BlockPoint,
                           rules: InvasionRules): List<BlockPoint> {
            if (attempt < DISTANT_ATTEMPTS) return listOf(center) + (1..3).map {
                departureCandidate(seed, id, attempt + it * DISTANT_ATTEMPTS, target, rules)
            }
            val band = departureBand(attempt, rules)
            if (band.isEmpty()) return emptyList()
            val dx = center.x.toDouble() - target.x
            val dz = center.z.toDouble() - target.z
            val length = hypot(dx, dz)
            if (length == 0.0) return emptyList()
            // Probe inward along this bearing, one chunk at a time. The first known
            // center gets a local scan, never a free pass through obstacles further in.
            return ((band.last downTo band.first step 16).toList() + band.first).distinct().map { radius ->
                target.copy(x = target.x + (radius * dx / length).roundToInt(),
                    z = target.z + (radius * dz / length).roundToInt())
            }
        }

        const val SITE_RADIUS = 8
        private val siteOffsets = (-SITE_RADIUS..SITE_RADIUS).flatMap { x ->
            (-SITE_RADIUS..SITE_RADIUS).map { z -> x to z }
        }.filter { (x, z) -> x * x + z * z <= SITE_RADIUS * SITE_RADIUS }
            .sortedBy { (x, z) -> x * x + z * z }

        fun withinDepartureSite(site: BlockPoint, point: BlockPoint) = site.dimension == point.dimension &&
            hypot(site.x.toDouble() - point.x, site.z.toDouble() - point.z) <= SITE_RADIUS

        fun departureColumns(site: BlockPoint, goal: BlockPoint, band: IntRange) = siteOffsets.asSequence()
            .map { (dx, dz) -> site.copy(x = site.x + dx, z = site.z + dz) }
            .filter { it.dimension == goal.dimension && hypot(it.x.toDouble() - goal.x, it.z.toDouble() - goal.z) in
                band.first.toDouble()..band.last.toDouble() }

        fun departureCandidate(seed: Long, id: String, attempt: Int, target: BlockPoint, rules: InvasionRules): BlockPoint {
            val random = Random(stableSeed(seed, id, "virtual_origin", attempt))
            val min = rules.strategicOriginMinimumBlocks
            val max = rules.strategicOriginMaximumBlocks
            val radius = random.nextInt(min, max + 1)
            val angle = random.nextDouble() * Math.PI * 2
            val dx = (cos(angle) * radius).roundToInt()
            val dz = (sin(angle) * radius).roundToInt()
            // Rounding a diagonal on either boundary can put the actual column outside the band.
            return if (hypot(dx.toDouble(), dz.toDouble()) in min.toDouble()..max.toDouble())
                target.copy(x = target.x + dx, z = target.z + dz) else target.copy(x = target.x + radius)
        }

        internal fun stableSeed(vararg values: Any): Long = values.fold(-3750763034362895579L) { hash, value ->
            value.toString().fold(hash) { next, character -> (next xor character.code.toLong()) * 1099511628211L }
        }
        fun chooseTarget(
            invasion: InvasionState, players: Map<String, PlayerObservation>, requireFamiliar: Boolean = true,
        ): PlayerObservation? {
            invasion.ambushTarget?.let { id -> return players[id]?.takeIf { it.eligible && it.physicallyAvailable } }
            return players[invasion.targetPlayerId]?.takeIf { it.eligible && it.physicallyAvailable && (!requireFamiliar || it.regionFamiliar) }
                ?: invasion.participantPlayerIds.asSequence().mapNotNull(players::get)
                    .filter { it.eligible && it.physicallyAvailable && (!requireFamiliar || it.regionFamiliar) }
                    .minWithOrNull(compareBy<PlayerObservation> { distanceSquared(it.position, invasion.routeTarget) }
                        .thenBy { it.playerId })
        }

        private fun moved(a: BlockPoint, b: BlockPoint) =
            a.dimension != b.dimension || maxOf(abs(a.x - b.x), abs(a.z - b.z)) > 16
        private fun close(a: PlayerObservation, b: PlayerObservation, radius: Int): Boolean {
            val pa = a.position ?: return false
            val pb = b.position ?: return false
            return pa.dimension == pb.dimension && distanceSquared(pa, pb) <= radius.toLong() * radius
        }
        private fun distanceSquared(a: BlockPoint?, b: BlockPoint?): Long {
            if (a == null || b == null || a.dimension != b.dimension) return Long.MAX_VALUE
            val dx = (a.x - b.x).toLong()
            val dz = (a.z - b.z).toLong()
            return dx * dx + dz * dz
        }
        private fun <T> rotate(values: List<T>, offset: Int) = values.drop(offset) + values.take(offset)
    }
}

object EncounterPolicy {
    fun memberCount(kind: EncounterKind, intensity: Int, players: Int, rules: InvasionRules): Int {
        require(players > 0 && intensity in 0..rules.maximumIntensity)
        fun interpolate(minimum: Int, maximum: Int): Long = minimum.toLong() +
            (maximum.toLong() - minimum) * intensity / rules.maximumIntensity.coerceAtLeast(1)
        return when (kind) {
            EncounterKind.SCOUT -> (interpolate(rules.scoutMinimumMembers, rules.scoutMaximumMembers) +
                2L * (players - 1)).coerceAtMost(rules.scoutGroupCap.toLong()).toInt()
            EncounterKind.ASSAULT -> {
                val base = interpolate(rules.assaultMinimumMembers, rules.assaultMaximumMembers)
                ((base * (players.toLong() + 1) + 1) / 2).coerceAtMost(rules.assaultGroupCap.toLong()).toInt()
            }
        }
    }
    fun waveBudget(size: Int, intensity: Int, waveIndex: Int) =
        (size * (2.25 + 0.25 * intensity + 0.25 * waveIndex)).roundToInt()
}

object RosterPlanner {
    internal fun hasRequiredOpeningRecruit(recruits: List<RecruitSpec>): Boolean =
        available(recruits, EncounterKind.ASSAULT, 0, 0).any {
            !it.optional && it.cost <= EncounterPolicy.waveBudget(1, 0, 0)
        }

    internal fun feasibleMemberCount(
        recruits: List<RecruitSpec>, kind: EncounterKind, intensity: Int, waveCount: Int, requested: Int,
    ): Int {
        val pools = (0 until waveCount).map { wave ->
            available(recruits, kind, intensity, wave).sortedBy(RecruitSpec::cost)
        }
        // All stored waves use the same size; a later wave cannot make up for a short opening roster.
        return (requested downTo 1).first { size ->
            pools.indices.all { wave ->
                minimumCost(pools[wave], emptyMap(), size) <= budgetFor(kind, size, intensity, wave).toLong()
            }
        }
    }

    private fun available(recruits: List<RecruitSpec>, kind: EncounterKind, intensity: Int, waveIndex: Int) =
        recruits.filter {
            it.unlockIntensity <= intensity && (it.entityId != "minecraft:ravager" || intensity >= 5) &&
                (kind == EncounterKind.ASSAULT && waveIndex > 0 || it.role in OPENING_ROLES)
        }

    private fun budgetFor(kind: EncounterKind, size: Int, intensity: Int, waveIndex: Int) =
        if (kind == EncounterKind.SCOUT) size * 3 else EncounterPolicy.waveBudget(size, intensity, waveIndex)

    private val OPENING_ROLES = setOf(RecruitRole.LINE, RecruitRole.RANGED)
    private val SINGLE_SLOT_ROLES = setOf(RecruitRole.SUPPORT, RecruitRole.ELITE)

    /** Cheapest possible completion, honoring both individual capacities and shared role limits. */
    private fun minimumCost(
        cheapestFirst: List<RecruitSpec>, taken: Map<RecruitSpec, Int>, slots: Int, next: RecruitSpec? = null,
    ): Long {
        var left = slots
        var cost = 0L
        val usedRoles = taken.keys.mapTo(mutableSetOf(), RecruitSpec::role)
        if (next != null) usedRoles += next.role
        for (recruit in cheapestFirst) {
            if (left == 0) break
            val available = recruit.maximumPerSquad - (taken[recruit] ?: 0) - (if (recruit == next) 1 else 0)
            if (available <= 0) continue
            val count = if (recruit.role in SINGLE_SLOT_ROLES) {
                if (!usedRoles.add(recruit.role)) continue
                1
            } else minOf(left, available)
            cost += count.toLong() * recruit.cost
            left -= count
        }
        return if (left == 0) cost else Long.MAX_VALUE
    }

    fun planWave(
        recruits: List<RecruitSpec>, kind: EncounterKind, intensity: Int, waveIndex: Int,
        memberCount: Int, encounterId: String, worldSeed: Long,
    ): WavePlan {
        val available = available(recruits, kind, intensity, waveIndex).sortedBy(RecruitSpec::entityId)
        val cheapestFirst = available.sortedBy(RecruitSpec::cost)
        val budget = budgetFor(kind, memberCount, intensity, waveIndex)
        val random = Random(InvasionDirector.stableSeed(worldSeed, encounterId, waveIndex))
        val chosen = ArrayList<RecruitSpec>(memberCount)
        val taken = mutableMapOf<RecruitSpec, Int>()
        var remaining = budget.toLong()
        fun add(candidates: List<RecruitSpec>): Boolean {
            val slotsAfter = memberCount - chosen.size - 1
            if (slotsAfter < 0) return false
            val usable = candidates.filter { recruit ->
                (taken[recruit] ?: 0) < recruit.maximumPerSquad &&
                    minimumCost(cheapestFirst, taken, slotsAfter, recruit) <= remaining - recruit.cost
            }
            if (usable.isEmpty()) return false
            val selected = weighted(usable, random)
            chosen += selected
            taken[selected] = (taken[selected] ?: 0) + 1
            remaining -= selected.cost
            return true
        }
        if (kind == EncounterKind.ASSAULT && waveIndex == 2 && intensity >= 3)
            add(available.filter { it.role == RecruitRole.ELITE })
        if (kind == EncounterKind.ASSAULT && waveIndex >= 1)
            add(available.filter { it.role == RecruitRole.FRONTLINE })
        if (waveIndex == 1) add(available.filter { it.role == RecruitRole.SUPPORT })
        while (chosen.size < memberCount) {
            val candidates = available.filter { candidate ->
                candidate.role !in SINGLE_SLOT_ROLES || taken.keys.none { it.role == candidate.role }
            }
            if (!add(candidates)) break
        }
        require(chosen.size == memberCount) { "budget $budget cannot form $memberCount-member $kind wave $waveIndex" }
        val members = chosen.mapIndexed { index, recruit ->
            MemberPlan("wave:$waveIndex:member:${index + 1}", recruit.entityId, recruit.cost, waveIndex)
        }
        require(members.sumOf(MemberPlan::cost) <= budget)
        return WavePlan(waveIndex, budget, members)
    }

    private fun weighted(candidates: List<RecruitSpec>, random: Random): RecruitSpec {
        var cursor = random.nextInt(candidates.sumOf(RecruitSpec::weight))
        candidates.forEach { candidate ->
            cursor -= candidate.weight
            if (cursor < 0) return candidate
        }
        return candidates.last()
    }
}
