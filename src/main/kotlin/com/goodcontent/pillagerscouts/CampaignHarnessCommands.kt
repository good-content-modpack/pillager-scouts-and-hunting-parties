package com.goodcontent.pillagerscouts

import com.goodcontent.pillagerscouts.core.DirectorCommand
import com.goodcontent.pillagerscouts.core.EncounterKind
import com.goodcontent.pillagerscouts.core.InvasionPhase
import com.goodcontent.pillagerscouts.core.MemberDefeatObservation
import com.goodcontent.pillagerscouts.data.PillagerWorldData
import com.goodcontent.pillagerscouts.system.InvasionRuntime
import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.GameType
import java.util.UUID
import java.util.WeakHashMap

object CampaignHarnessCommands {
    private const val ENABLED_PROPERTY = "pillager_scouts.harness"
    private val protectedRuns = WeakHashMap<MinecraftServer, MutableMap<UUID, String>>()

    fun forgetProtection(player: ServerPlayer) { protectedRuns[player.server]?.remove(player.uuid) }
    fun forgetProtection(server: MinecraftServer) { protectedRuns.remove(server) }

    fun isProtected(player: ServerPlayer): Boolean {
        val run = protectedRuns[player.server]?.get(player.uuid) ?: return false
        if (enabled() && PillagerCampaignsConfig.enabled.get() && player.gameMode.gameModeForPlayer == GameType.SURVIVAL &&
            PillagerWorldData.get(player.server).activeInvasionIdFor(player.uuid.toString()) == run) return true
        forgetProtection(player)
        return false
    }

    fun enabled(): Boolean = java.lang.Boolean.getBoolean(ENABLED_PROPERTY)

    fun register(): LiteralArgumentBuilder<CommandSourceStack> = Commands.literal("harness")
        .requires { it.hasPermission(4) }
        .then(Commands.literal("spawn")
            .then(spawnKind("scout", EncounterKind.SCOUT))
            .then(spawnKind("assault", EncounterKind.ASSAULT)))
        .then(Commands.literal("next_wave")
            .then(Commands.argument("player", EntityArgument.player())
                .executes { nextWave(it.source, EntityArgument.getPlayer(it, "player")) }))
        .then(Commands.literal("protect")
            .then(Commands.argument("player", EntityArgument.player())
                .executes { protect(it.source, EntityArgument.getPlayer(it, "player")) }))

    private fun spawnKind(name: String, kind: EncounterKind): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal(name).then(Commands.literal("routed").then(Commands.argument("player", EntityArgument.player())
            .executes { spawn(it.source, EntityArgument.getPlayer(it, "player"), kind, null) }
            .then(Commands.argument("intensity", IntegerArgumentType.integer(0, 5))
                .executes { spawn(it.source, EntityArgument.getPlayer(it, "player"), kind,
                    IntegerArgumentType.getInteger(it, "intensity")) })))

    private fun spawn(source: CommandSourceStack, player: ServerPlayer, kind: EncounterKind, intensity: Int?): Int {
        val observation = PillagerCampaignsEvents.observePlayer(player)
        if (!observation.eligible || !observation.surfaceEligible || !observation.physicallyAvailable || !observation.regionFamiliar) {
            source.sendFailure(Component.literal("Harness target must be a living Survival player at an established Overworld surface"))
            return 0
        }
        if (CampaignDebug.forPlayer(player.uuid.toString()) != null) {
            source.sendFailure(Component.literal("Stop the debug run before using the campaign harness"))
            return 0
        }
        if (invasionFor(player) != null) {
            source.sendFailure(Component.literal("Player already belongs to an active campaign; reset it first"))
            return 0
        }
        PillagerCampaignsEvents.advance(source.server, 0L, listOf(
            DirectorCommand.Force(player.uuid.toString(), kind, expediteTravel = true, intensity = intensity),
        ), playersOverride = listOf(observation))
        val invasion = invasionFor(player)
        if (invasion?.kind != kind) {
            source.sendFailure(Component.literal("Harness could not create the requested campaign kind for the target player"))
            return 0
        }
        PillagerCampaignsEvents.advance(source.server, 0L, playersOverride = listOf(observation))
        source.sendSuccess({ Component.literal(
            "Harness queued ${kind.name.lowercase()} ${invasion.invasionId} for ${player.scoreboardName}" +
                " intensity=${invasion.intensity}; validating the full route before spawning",
        ) }, true)
        return Command.SINGLE_SUCCESS
    }

    private fun nextWave(source: CommandSourceStack, player: ServerPlayer): Int {
        val invasion = invasionFor(player)
        if (invasion == null || invasion.kind != EncounterKind.ASSAULT) {
            source.sendFailure(Component.literal("Player does not belong to an active assault"))
            return 0
        }
        val wave = invasion.waves[invasion.currentWave]
        val snapshot = PillagerWorldData.get(source.server).snapshot()
        if (invasion.phase != InvasionPhase.ACTIVE || invasion.pillageUntilTick != null ||
            wave.materializedMembers < wave.members.size || snapshot.pendingEffects.values.any { it.invasionId == invasion.invasionId }) {
            source.sendFailure(Component.literal("Current assault wave must be fully materialized with no pending effects"))
            return 0
        }
        if (invasion.currentWave == invasion.waves.lastIndex &&
            invasion.waves.take(invasion.currentWave).any { prior -> prior.members.any { it.memberId !in invasion.defeatedMemberIds } }) {
            source.sendFailure(Component.literal("Earlier wave survivors must be defeated before the final wave can resolve"))
            return 0
        }
        val undefeated = wave.members.map { it.memberId }.filterNot { it in invasion.defeatedMemberIds }.toSet()
        val loaded = InvasionRuntime.liveMembers(source.server, invasion.invasionId).filter { mob ->
            mob.isAlive && mob.persistentData.getInt(InvasionRuntime.WAVE_TAG) == invasion.currentWave &&
                InvasionRuntime.memberId(mob) in undefeated &&
                invasion.acceptsMaterializedEntity(InvasionRuntime.memberId(mob), mob.stringUUID)
        }
        if (loaded.size != undefeated.size || loaded.map(InvasionRuntime::memberId).toSet() != undefeated) {
            source.sendFailure(Component.literal("All remaining current-wave members must be loaded and uniquely identified"))
            return 0
        }
        val participants = source.server.playerList.players.filter { it.uuid.toString() in invasion.participantPlayerIds }
            .map(PillagerCampaignsEvents::observePlayer)
        loaded.forEach { it.discard() }
        PillagerCampaignsEvents.advance(
            source.server, 0L,
            injectedDefeats = undefeated.map { MemberDefeatObservation(invasion.invasionId, it) },
            playersOverride = participants,
            effectScope = { it.invasionId == invasion.invasionId },
        )
        val after = invasionFor(player)
        if (after != null && (after.invasionId != invasion.invasionId || after.currentWave <= invasion.currentWave)) {
            source.sendFailure(Component.literal("Director did not advance the current assault wave"))
            return 0
        }
        val message = if (after == null) {
            "Harness completed assault for ${player.scoreboardName}"
        } else {
            "Harness advanced ${player.scoreboardName} to assault wave ${after.currentWave + 1}/${after.waves.size}"
        }
        source.sendSuccess({ Component.literal(message) }, true)
        return Command.SINGLE_SUCCESS
    }

    private fun protect(source: CommandSourceStack, player: ServerPlayer): Int {
        if (player.gameMode.gameModeForPlayer != GameType.SURVIVAL || !player.isAlive) {
            source.sendFailure(Component.literal("Harness target must be a living Survival player before protection is enabled"))
            return 0
        }
        val invasion = invasionFor(player)
        if (invasion == null || invasion.pillageUntilTick != null) {
            source.sendFailure(Component.literal("Harness protection requires a living participant in an active campaign"))
            return 0
        }
        protectedRuns.getOrPut(player.server) { mutableMapOf() }[player.uuid] = invasion.invasionId
        source.sendSuccess({ Component.literal("Protected ${player.scoreboardName} for this harness campaign only") }, true)
        return Command.SINGLE_SUCCESS
    }

    private fun invasionFor(player: ServerPlayer) = PillagerWorldData.get(player.server).snapshot().let { snapshot ->
        val track = snapshot.tracks[player.uuid.toString()]
        track?.invasion ?: track?.joinedInvasionId?.let { joined ->
            snapshot.tracks.values.mapNotNull { it.invasion }.firstOrNull { it.invasionId == joined }
        }
    }
}
