package com.bettercontent.betterpillagercampaigns

import com.bettercontent.betterpillagercampaigns.core.*
import com.bettercontent.betterpillagercampaigns.data.PillagerWorldData
import com.bettercontent.betterpillagercampaigns.system.CampaignDeparture
import com.bettercontent.betterpillagercampaigns.system.InvasionRoster
import com.bettercontent.betterpillagercampaigns.system.InvasionRuntime
import com.bettercontent.betterpillagercampaigns.system.VirtualCampaignRouting
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer

/** Server-thread sessions. Route jobs, actual mobs and admission limits are shared with normal play. */
internal object CampaignDebug {
    private class Session(val run: CampaignDebugRun) {
        val defeats = linkedSetOf<MemberDefeatObservation>()
        var combat = false
        var died = false
    }
    private val sessions = linkedMapOf<String, Session>()
    fun runs() = sessions.values.map { it.run }
    fun forPlayer(id: String) = sessions[id]?.run
    fun invasion(id: String): InvasionState? = if (id.startsWith("debug:"))
        sessions.values.firstOrNull { it.run.id == id }?.run?.track?.invasion else null

    fun population(server: MinecraftServer, normal: Collection<PlayerPressureTrack>): Int {
        val live = InvasionRuntime.liveCampaignPopulation(server)
        if (sessions.isEmpty()) return live
        val tracked = (normal.asSequence() + sessions.values.asSequence().map { it.run.track })
            .mapNotNull { it.invasion }.sumOf { invasion ->
                invasion.waves.sumOf { it.materializedMembers } - invasion.defeatedMemberIds.size
            }
        return maxOf(live, tracked)
    }

    fun control(player: ServerPlayer, action: String): String? {
        val id = player.uuid.toString()
        val server = player.server
        if (action == "start" || action == "gauntlet") {
            if (!PillagerCampaignsConfig.enabled.get()) return "Campaigns disabled"
            val observation = PillagerCampaignsEvents.observePlayer(player)
            if (!observation.eligible || !observation.surfaceEligible || !observation.physicallyAvailable)
                return "Requires a living Survival player near the Overworld surface"
            if (action == "start" && !observation.regionFamiliar)
                return "Requires 30 minutes of regional presence; gauntlet uses a temporary 10-second regional check"
            val snapshot = PillagerWorldData.get(server).snapshot()
            val track = snapshot.tracks[id]
            if (id in sessions || track?.invasion != null || track?.joinedInvasionId != null)
                return "Player already belongs to a campaign or debug run"
            val spec = InvasionRoster.runtimeSpec()
            sessions[id] = Session(CampaignDebugRun(id, action == "gauntlet", snapshot, spec) { target, proposed ->
                CampaignDeparture.select(server.overworld(), target, proposed, spec.rules.approachMaximumBlocks)
            })
            return null
        }
        val session = sessions[id] ?: return "No debug run for this player; natural campaigns cannot be controlled"
        if (action == "stop") {
            stop(server, id)
            return null
        }
        return session.run.control(action)
    }

    fun stop(server: MinecraftServer, playerId: String) {
        val run = sessions.remove(playerId)?.run ?: return
        VirtualCampaignRouting.discard(run.id)
        InvasionRuntime.retire(server, run.id)
    }

    fun stopAll(server: MinecraftServer) { sessions.keys.toList().forEach { stop(server, it) } }
    fun clear() { sessions.clear() }

    fun defeated(id: String, member: String) {
        sessions.values.firstOrNull { it.run.id == id }?.defeats?.add(MemberDefeatObservation(id, member))
    }
    fun combat(id: String) { sessions.values.firstOrNull { it.run.id == id }?.combat = true }
    fun died(player: ServerPlayer) {
        val id = player.uuid.toString()
        val session = sessions[id] ?: return
        if (session.run.track.invasion == null) stop(player.server, id) else {
            session.died = true
            if (session.run.paused) session.run.control("resume")
        }
    }

    fun tick(server: MinecraftServer) {
        if (sessions.isEmpty() || server.overworld().gameTime % 20L != 0L) return
        val normal = PillagerWorldData.get(server).snapshot().tracks.values
        for ((id, session) in sessions.toMap()) {
            val player = server.playerList.getPlayer(java.util.UUID.fromString(id))
            if (player == null) { stop(server, id); continue }
            val run = session.run
            if (run.paused) continue
            val players = listOf(run.observe(PillagerCampaignsEvents.observePlayer(player)))
            val routes = PillagerCampaignsEvents.routes(server, players, listOf(run.track), run.rules)
            val now = server.overworld().gameTime
            val population = population(server, normal)
            val recent = InvasionRuntime.spawnsLastSecond(now)
            val frame = DirectorFrame(20L, players, strategicRoutes = routes,
                memberDefeats = session.defeats.toList(),
                combat = if (session.combat) listOf(CombatObservation(run.id)) else emptyList(),
                targetDeaths = if (session.died) listOf(TargetDeathObservation(id)) else emptyList(),
                liveCampaignMobs = population, secondSpawnCount = recent)
            session.defeats.clear()
            session.combat = false
            session.died = false
            // A previously queued packet may still be waiting for nonblocking terrain reads.
            // Check the real remaining capacity again before executing it, not just when queued.
            val available = minOf(run.rules.maximumSpawnsPerTick - InvasionRuntime.spawnsThisTick(now),
                run.rules.maximumSpawnsPerSecond - recent, run.rules.globalCampaignMobCap - population)
            val effects = run.transition(frame).effects.filter {
                it.kind != EffectKind.MATERIALIZE || (it.members.size <= available && players.single().let { target ->
                    target.eligible && target.physicallyAvailable && target.surfaceEligible && target.regionFamiliar
                })
            }
            val results = InvasionRuntime.execute(server, effects)
            if (results.isNotEmpty()) run.transition(DirectorFrame(0, effectResults = results))
            if (run.finished) stop(server, id)
        }
    }
}
