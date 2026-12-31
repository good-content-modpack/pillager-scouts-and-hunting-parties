package com.goodcontent.pillagerscouts.core

import java.util.UUID

/** A disposable, single-player director. Neither its clock nor its effects enter the world snapshot. */
class CampaignDebugRun(
    val playerId: String,
    val accelerated: Boolean,
    source: DirectorSnapshot,
    spec: InvasionRuntimeSpec,
    selectDeparture: ((BlockPoint, BlockPoint) -> BlockPoint)?,
) {
    val id = "debug:${UUID.randomUUID()}"
    // Dispatch at ~15s, rendezvous at ~60s, then two normal progress gates of at most 30s each.
    val rules = if (!accelerated) spec.rules else spec.rules.copy(
        assaultWarningSurfaceTicks = 300L,
        assaultStrategicMilliBlocksPerTick = (spec.rules.strategicOriginMaximumBlocks * 1000 + 899) / 900,
        waveProgressTimeoutTicks = minOf(600L, spec.rules.waveProgressTimeoutTicks),
    )
    private val lead = (rules.strategicOriginMaximumBlocks * 1000L + rules.assaultStrategicMilliBlocksPerTick - 1) /
        rules.assaultStrategicMilliBlocksPerTick
    val track = PlayerPressureTrack(playerId,
        eligibleTicks = source.tracks[playerId]?.eligibleTicks ?: 0,
        assaultIntensity = source.tracks[playerId]?.assaultIntensity ?: 0,
        nextScoutEligibleTick = Long.MAX_VALUE,
    ).apply { nextAssaultEligibleTick = eligibleTicks + if (accelerated) 1200L else lead }
    // Keep room for backdating a completed wave's timeout without crossing the -1 (not started) sentinel.
    private val state = DirectorSnapshot(worldSeed = source.worldSeed, tick = rules.waveProgressTimeoutTicks,
        tracks = linkedMapOf(playerId to track))
    private val director = InvasionDirector.debug(state, InvasionRuntimeSpec.create(rules, spec.recruits), id, selectDeparture)
    private val presence = RegionalPresence()
    var paused = false
        private set
    val finished get() = track.encounterSequence > 0 && track.invasion == null
    val mode get() = (if (accelerated) "gauntlet" else "start") + if (paused) ":paused" else ""
    val tick get() = state.tick

    init {
        val active = source.tracks[playerId]
        require(active?.invasion == null && active?.joinedInvasionId == null)
    }

    // Sample actual online ticks and apply the normal distance weighting, but only require ten
    // seconds in the accelerated fixture. Never credit simulated ticks to regional history.
    fun recordPresence(position: BlockPoint) {
        if (accelerated && !paused) presence.record(position)
    }
    fun familiar(position: BlockPoint) = accelerated && presence.accumulatedTicks(position) >= 200

    fun observe(player: PlayerObservation): PlayerObservation = player.copy(
        regionFamiliar = player.regionFamiliar || player.position?.let(::familiar) == true)

    fun transition(frame: DirectorFrame): DirectorTransition {
        require(frame.players.all { it.playerId == playerId } && frame.commands.isEmpty())
        if (paused || finished) return DirectorTransition(emptyList(), emptyList())
        val invasion = track.invasion
        // A late proof cannot collapse the warning and first packet into the same tick.
        if (invasion != null && !invasion.warningIssued && frame.strategicRoutes.any {
                it.invasionId == id && it.target == invasion.routeTarget && it.route.isNotEmpty()
            }) {
            invasion.scheduledArrivalEligibleTick = maxOf(invasion.scheduledArrivalEligibleTick,
                invasion.eligibleClock(track.eligibleTicks) + frame.elapsedTicks + rules.assaultWarningSurfaceTicks)
        }
        return director.transition(frame)
    }

    /** Only expire a timer. The next real frame must still satisfy every non-time gate. */
    fun control(action: String, pendingDeath: Boolean = false): String? {
        when (action) {
            "pause" -> {
                if (pendingDeath || track.invasion?.pillageUntilTick != null) return "Post-death retirement in progress"
                if (paused) return "Already paused"
                paused = true
            }
            "resume" -> if (!paused) return "Not paused" else paused = false
            "advance" -> {
                if (paused) return "Resume the debug run first"
                val invasion = track.invasion
                when {
                    invasion == null -> {
                        val deadline = track.eligibleTicks + lead
                        if (track.nextAssaultEligibleTick <= deadline) return "Waiting for eligible dispatch; no timer to advance"
                        track.nextAssaultEligibleTick = deadline
                    }
                    invasion.pillageUntilTick != null -> return "Post-death retirement in progress"
                    invasion.phase == InvasionPhase.APPROACHING -> {
                        if (invasion.strategicTravelMilliBlocks < invasion.strategicJourneyTotalMilliBlocks ||
                            invasion.eligibleClock(track.eligibleTicks) < invasion.scheduledArrivalEligibleTick - rules.assaultWarningSurfaceTicks) {
                            invasion.strategicTravelMilliBlocks = invasion.strategicJourneyTotalMilliBlocks
                            invasion.strategicPosition = invasion.routeTarget
                            invasion.scheduledArrivalEligibleTick = invasion.eligibleClock(track.eligibleTicks) + rules.assaultWarningSurfaceTicks
                        } else if (invasion.warningIssued && invasion.strategicFrontier == StrategicFrontier.OPEN) {
                            invasion.scheduledArrivalEligibleTick = invasion.eligibleClock(track.eligibleTicks)
                        } else return "Waiting for a validated route and warning: ${invasion.lastRouteFailure}"
                    }
                    invasion.phase == InvasionPhase.ACTIVE -> {
                        val wave = invasion.waves[invasion.currentWave]
                        if (invasion.currentWave == invasion.waves.lastIndex) return "Final wave; defeat it or stop the run"
                        if (wave.materializedMembers != wave.members.size || wave.startedTick < 0 || state.pendingEffects.isNotEmpty())
                            return "Wave has not fully materialized"
                        wave.startedActiveTick = invasion.activeTicks - rules.waveProgressTimeoutTicks
                    }
                    else -> return "Waiting for ${invasion.phase}"
                }
            }
            else -> return "Unknown debug action"
        }
        return null
    }
}

fun DirectorSnapshot.invasionFor(playerId: String): InvasionState? {
    val track = tracks[playerId] ?: return null
    track.invasion?.let { return it }
    val joined = track.joinedInvasionId ?: return null
    return tracks.values.firstNotNullOfOrNull { it.invasion?.takeIf { invasion -> invasion.invasionId == joined } }
}
