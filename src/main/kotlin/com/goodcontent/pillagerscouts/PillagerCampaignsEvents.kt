package com.goodcontent.pillagerscouts

import com.goodcontent.pillagerscouts.core.*
import com.goodcontent.pillagerscouts.data.PillagerWorldData
import com.goodcontent.pillagerscouts.system.InvasionRoster
import com.goodcontent.pillagerscouts.system.IncursionCombat
import com.goodcontent.pillagerscouts.system.InvasionRuntime
import com.goodcontent.pillagerscouts.system.LoadedSpawnChecks
import com.goodcontent.pillagerscouts.system.InjuryCompat
import com.goodcontent.pillagerscouts.system.CampaignCombatJournal
import com.goodcontent.pillagerscouts.system.CampaignHuntGoal
import com.goodcontent.pillagerscouts.system.VirtualCampaignRouting
import net.minecraft.world.entity.projectile.Projectile
import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.StringArgumentType
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Mob
import net.minecraft.world.level.GameRules
import net.minecraft.world.level.GameType
import net.minecraft.world.level.Level
import net.minecraft.world.level.storage.LevelResource
import net.minecraftforge.event.RegisterCommandsEvent
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.entity.EntityJoinLevelEvent
import net.minecraftforge.event.entity.living.LivingDeathEvent
import net.minecraftforge.event.entity.living.LivingEvent
import net.minecraftforge.event.entity.living.LivingHurtEvent
import net.minecraftforge.event.level.ChunkEvent
import net.minecraftforge.event.server.ServerStartedEvent
import net.minecraftforge.event.server.ServerStoppedEvent
import net.minecraftforge.event.server.ServerStoppingEvent
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.eventbus.api.SubscribeEvent
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.WeakHashMap

object PillagerCampaignsEvents {
    private val nextStrategicRouteAttempt = mutableMapOf<String, Long>()
    private val observations = Collections.synchronizedMap(WeakHashMap<MinecraftServer, CampaignCombatJournal>())
    private fun journal(server: MinecraftServer) = observations.computeIfAbsent(server) { CampaignCombatJournal() }

    @SubscribeEvent
    fun onServerStarted(event: ServerStartedEvent) {
        if (PillagerCampaignsConfig.disableVanillaPatrolSpawning.get()) {
            event.server.gameRules.getRule(GameRules.RULE_DO_PATROL_SPAWNING).set(false, event.server)
        }
        PillagerWorldData.get(event.server).attach(InvasionRoster.runtimeSpec(event.server))
        nextStrategicRouteAttempt.clear()
        VirtualCampaignRouting.clear()
    }

    @SubscribeEvent
    fun onLogout(event: PlayerEvent.PlayerLoggedOutEvent) {
        val player = event.entity as? ServerPlayer ?: return
        CampaignHarnessCommands.forgetProtection(player)
        CampaignDebug.stop(player.server, player.uuid.toString())
    }

    @SubscribeEvent
    fun onDimensionChange(event: PlayerEvent.PlayerChangedDimensionEvent) {
        val player = event.entity as? ServerPlayer ?: return
        CampaignHarnessCommands.forgetProtection(player)
        CampaignDebug.stop(player.server, player.uuid.toString())
    }

    @SubscribeEvent
    fun onServerStopping(event: ServerStoppingEvent) {
        val server = event.server
        observations[server]?.drain()?.let { PillagerWorldData.get(server).flushCombat(it) }
        CampaignDebug.stopAll(server)
    }

    @SubscribeEvent
    fun onServerStopped(event: ServerStoppedEvent) {
        observations.remove(event.server)
        CampaignHarnessCommands.forgetProtection(event.server)
        InvasionRuntime.clearSpawnBudget(event.server)
        InvasionRoster.invalidate(event.server)
        CampaignDebug.clear()
        VirtualCampaignRouting.clear()
    }

    @SubscribeEvent
    fun afterDataReload(event: net.minecraftforge.event.OnDatapackSyncEvent) {
        if (event.player == null) InvasionRoster.invalidate(event.playerList.server)
    }

    @SubscribeEvent
    fun onServerTick(event: TickEvent.ServerTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val server = event.server
        if (!PillagerCampaignsConfig.enabled.get()) {
            CampaignDebug.stopAll(server)
            return
        }
        if (PillagerWorldData.get(server).isReadOnly()) return
        VirtualCampaignRouting.tick()
        // Sample the actual online state every tick, never the elapsed campaign/world clock.
        server.playerList.players.forEach(::recordOnlinePresence)
        val now = server.overworld().gameTime
        val interval = PillagerCampaignsConfig.intervalTicks.get().toLong()
        if (now % interval != 0L) {
            CampaignDebug.tick(server)
            return
        }
        val observedPlayers = server.playerList.players.map(::observePlayer)
        val players = if (CampaignHarnessCommands.enabled()) {
            val tracks = PillagerWorldData.get(server).snapshotTracks()
            observedPlayers.filter { player ->
                val track = tracks[player.playerId]
                track?.invasion != null || track?.joinedInvasionId != null
            }
        } else {
            observedPlayers
        }
        advance(server, interval, playersOverride = players)
        CampaignDebug.tick(server)
    }

    internal fun advance(
        server: MinecraftServer,
        elapsedTicks: Long,
        commands: List<DirectorCommand> = emptyList(),
        injectedDefeats: List<MemberDefeatObservation> = emptyList(),
        playersOverride: List<PlayerObservation>? = null,
        effectScope: (com.goodcontent.pillagerscouts.core.DirectorEffect) -> Boolean = { true },
    ): DirectorTransition {
        val data = PillagerWorldData.get(server)
        if (data.isReadOnly()) return DirectorTransition(emptyList(), emptyList())
        val spec = InvasionRoster.runtimeSpec(server)
        val tracks = data.snapshotTracks().values
        val liveInvasions = tracks.mapNotNull { it.invasion?.invasionId }.toSet() + CampaignDebug.runs().map { it.id }
        nextStrategicRouteAttempt.keys.retainAll(liveInvasions)
        VirtualCampaignRouting.retain(liveInvasions)
        val players = (playersOverride ?: server.playerList.players.map(::observePlayer))
            .filter { CampaignDebug.forPlayer(it.playerId) == null }
        val combat = observations[server]?.drain()
        val frame = DirectorFrame(
            elapsedTicks = elapsedTicks,
            players = players,
            strategicRoutes = routes(server, players, tracks, spec.rules),
            deploymentTriggers = deploymentTriggers(server, players, tracks),
            memberDefeats = combat?.memberDefeats.orEmpty() + injectedDefeats,
            combat = combat?.combat.orEmpty(),
            targetDeaths = combat?.targetDeaths.orEmpty(),
            commands = commands,
            liveCampaignMobs = CampaignDebug.population(server, tracks),
            secondSpawnCount = InvasionRuntime.spawnsLastSecond(server),
        )
        val transition = data.transition(frame, spec)
        InvasionRuntime.execute(server, transition.effects.filter(effectScope), spec.rules) { results ->
            data.transition(DirectorFrame(0L, effectResults = results), spec)
        }
        for (event in transition.events) {
            val withdrawing = event.type == "withdrawal"
            if (!withdrawing && !(event.type == "resolved" && event.detail == "cleared")) continue
            val prior = tracks.firstNotNullOfOrNull { it.invasion?.takeIf { old -> old.invasionId == event.subjectId } } ?: continue
            if (prior.hunt?.withdrawing != true) InvasionRuntime.victory(server, prior, withdrawing)
        }
        return transition
    }

    /** A loaded chunk alone is not an ambush trigger (spawn chunks, other tickets, spectators).
     * Use simulation distance, not client tracking/view distance or a separate attack radius. */
    private fun deploymentTriggers(server: MinecraftServer, players: List<PlayerObservation>,
                                   tracks: Collection<PlayerPressureTrack>): Map<String, String> {
        val level = server.overworld()
        val eligible = players.filter { it.eligible && it.physicallyAvailable && it.surfaceEligible }.mapTo(hashSetOf()) { it.playerId }
        val occupied = tracks.associate { it.playerId to (it.invasion?.invasionId ?: it.joinedInvasionId) }
        val result = linkedMapOf<String, String>()
        for (invasion in tracks.mapNotNull { it.invasion }.sortedBy { it.waitingSince ?: Long.MAX_VALUE }) {
            val site = invasion.deployment ?: continue
            if (invasion.phase == InvasionPhase.RETIRING || invasion.waves.any { it.materializedMembers > 0 }) continue
            val pos = net.minecraft.core.BlockPos(site.x, site.y, site.z)
            if (!level.isPositionEntityTicking(pos)) continue
            val chunk = net.minecraft.world.level.ChunkPos(pos)
            val candidate = level.players().asSequence().filter { player ->
                val id = player.stringUUID
                id in eligible && (occupied[id] == null || occupied[id] == invasion.invasionId) &&
                    player.chunkPosition().getChessboardDistance(chunk) <= server.playerList.simulationDistance
            }.minWithOrNull(compareBy<ServerPlayer> { it.stringUUID != invasion.ambushTarget }
                .thenBy { it.stringUUID != invasion.targetPlayerId }
                .thenBy { it.distanceToSqr(site.x + 0.5, site.y.toDouble(), site.z + 0.5) }.thenBy { it.stringUUID })
            if (candidate != null) result[invasion.invasionId] = candidate.stringUUID
        }
        return result
    }

    internal fun routes(server: MinecraftServer, players: List<PlayerObservation>, tracks: Collection<PlayerPressureTrack>,
                        rules: InvasionRules): List<StrategicRouteObservation> {
        val now = server.overworld().gameTime
        val playersById = players.associateBy(PlayerObservation::playerId)
        return tracks.mapNotNull { track ->
            val invasion = track.invasion?.takeIf { it.phase == InvasionPhase.APPROACHING } ?: return@mapNotNull null
            val site = invasion.deployment
            if (site != null && invasion.ambushTarget == null) return@mapNotNull null
            if (site == null && players.none { it.playerId in invasion.participantPlayerIds && it.regionFamiliar && it.physicallyAvailable && it.eligible })
                return@mapNotNull null
            val target = invasion.routeTarget ?: return@mapNotNull null
            val localSearchTick = if (invasion.kind == EncounterKind.ASSAULT)
                (invasion.scheduledArrivalEligibleTick - rules.assaultWarningSurfaceTicks).coerceAtLeast(0L)
            else invasion.scheduledArrivalEligibleTick
            if (invasion.departureCandidate == null && (invasion.strategicJourneyTotalMilliBlocks <= 0L ||
                invasion.strategicTravelMilliBlocks < invasion.strategicJourneyTotalMilliBlocks ||
                invasion.eligibleClock(track.eligibleTicks) < localSearchTick)) return@mapNotNull null
            if (invasion.strategicRoute.isNotEmpty() && invasion.strategicFrontier == StrategicFrontier.OPEN)
                return@mapNotNull null
            val origin = invasion.strategicOrigin ?: invasion.departureCandidate ?: return@mapNotNull null
            val pursued = InvasionDirector.chooseTarget(invasion, playersById)?.takeIf { it.surfaceEligible }
                ?: return@mapNotNull null
            val goal = site ?: pursued.position ?: return@mapNotNull null
            val alternate = if (invasion.departureCandidate != null && InvasionDirector.canRace(invasion.departureAttempt))
                InvasionDirector.planningCenter(server.overworld().seed, invasion.invasionId,
                    invasion.departureAttempt + 1, target, rules).takeUnless { it == origin } else null
            val request = VirtualCampaignRouting.Request(track.playerId, invasion.invasionId, origin, target, pursued.playerId,
                candidate = invasion.departureCandidate != null, alternative = alternate,
                attempt = invasion.departureAttempt, rules = rules)
            VirtualCampaignRouting.poll(request)?.let { observation ->
                val cooldown = when {
                    // Ordinary exhausted searches are rescheduled by the director. Debug runs keep their ID.
                    request.candidate && observation.route.isEmpty() && invasion.departureAttempt >= InvasionDirector.TOTAL_ATTEMPTS - 1 -> 12L
                    observation.failureReason in setOf("virtual_search_budget", "virtual_witness_budget", "virtual_route_deadline") -> 4L
                    else -> 1L
                }
                nextStrategicRouteAttempt[invasion.invasionId] = now + rules.localApproachRetryTicks * cooldown
                return@mapNotNull observation
            }
            if (VirtualCampaignRouting.busy(request) || !VirtualCampaignRouting.hasCapacity() ||
                now < nextStrategicRouteAttempt.getOrDefault(invasion.invasionId, Long.MIN_VALUE)) return@mapNotNull null
            val band = if (site != null) VirtualCampaignRouting.Band(0, 0)
                else VirtualCampaignRouting.Band(rules.approachMinimumBlocks, rules.approachMaximumBlocks)
            val wave = invasion.waves[invasion.currentWave]
            val packetSize = minOf(wave.members.size - wave.queuedMembers, 6 * invasion.participantPlayerIds.size,
                rules.maximumSpawnsPerTick, rules.maximumSpawnsPerSecond).coerceAtLeast(1)
            val next = wave.members.drop(wave.queuedMembers).take(packetSize)
            if (next.isEmpty()) return@mapNotNull null
            val types = InvasionRuntime.packetTypes(next, invasion.intensity == 0) ?: return@mapNotNull null
            VirtualCampaignRouting.enqueue(server.overworld(), request, goal, band,
                if (site == null) invasion.usedAnchors else emptyList(), types)
            null
        }
    }

    @SubscribeEvent
    fun onChunkLoad(event: ChunkEvent.Load) = invalidateSavedRouteTerrain(event)

    @SubscribeEvent
    fun onChunkUnload(event: ChunkEvent.Unload) = invalidateSavedRouteTerrain(event)

    private fun invalidateSavedRouteTerrain(event: ChunkEvent) {
        val level = event.level as? net.minecraft.server.level.ServerLevel ?: return
        if (level.dimension() != Level.OVERWORLD || event.chunk !is net.minecraft.world.level.chunk.LevelChunk) return
        val pos = event.chunk.pos
        if (level.server.isSameThread) VirtualCampaignRouting.onResidencyChange(pos)
        else level.server.execute { VirtualCampaignRouting.onResidencyChange(pos) }
    }

    internal fun observePlayer(player: ServerPlayer): PlayerObservation {
        val eligible = player.serverLevel().dimension() == Level.OVERWORLD && player.gameMode.gameModeForPlayer == GameType.SURVIVAL
        return PlayerObservation(
            player.uuid.toString(), eligible,
            eligible && LoadedSpawnChecks.isNearSurface(player),
            physicallyAvailable = player.isAlive,
            position = BlockPoint(player.serverLevel().dimension().location().toString(), player.blockX, player.blockY, player.blockZ),
            lowHealth = InjuryCompat.semanticHealth(player) / player.maxHealth.coerceAtLeast(1.0f) < 0.35f,
            regionFamiliar = regionFamiliar(player),
        )
    }

    internal fun recordOnlinePresence(player: ServerPlayer) {
        if (!player.isAlive || player.gameMode.gameModeForPlayer != GameType.SURVIVAL) return
        val position = BlockPoint(player.serverLevel().dimension().location().toString(), player.blockX, player.blockY, player.blockZ)
        val id = player.uuid.toString()
        PillagerWorldData.get(player.serverLevel().server).recordPresence(id, position)
        CampaignDebug.forPlayer(id)?.recordPresence(position)
    }

    internal fun regionFamiliar(player: ServerPlayer): Boolean = PillagerWorldData.get(player.serverLevel().server)
        .regionFamiliar(player.uuid.toString(), BlockPoint(player.serverLevel().dimension().location().toString(),
            player.blockX, player.blockY, player.blockZ))

    @SubscribeEvent(priority = net.minecraftforge.eventbus.api.EventPriority.LOWEST)
    fun onLivingDeath(event: LivingDeathEvent) {
        val invasion = InvasionRuntime.invasionId(event.entity)
        val member = InvasionRuntime.memberId(event.entity)
        val server = (event.entity.level() as? net.minecraft.server.level.ServerLevel)?.server ?: return
        val data = PillagerWorldData.get(server)
        if (data.isReadOnly()) return
        if (invasion != null && member != null && !data.isQuarantined(invasion)) {
            if (invasion.startsWith("debug:")) CampaignDebug.defeated(invasion, member)
            else if (data.hasInvasion(invasion)) journal(server).defeated(invasion, member)
        }
        (event.entity as? ServerPlayer)?.let { player ->
            val id = player.uuid.toString()
            if (CampaignDebug.forPlayer(id) != null) CampaignDebug.died(player)
            else data.activeInvasionIdFor(id)?.let { journal(server).died(id, it) }
        }
    }

    @SubscribeEvent
    fun onTeleport(event: net.minecraftforge.event.entity.EntityTeleportEvent) {
        val mob = event.entity as? Mob ?: return
        if (InvasionRuntime.invasionId(mob) != null && IncursionCombat.force(mob) == IncursionForce.ENDERLINGS && event.isCancelable)
            event.isCanceled = true
    }

    @SubscribeEvent
    fun onTarget(event: net.minecraftforge.event.entity.living.LivingChangeTargetEvent) {
        val mob = event.entity as? Mob ?: return
        val id = InvasionRuntime.invasionId(mob) ?: return
        if (IncursionCombat.withdrawing(mob) || InvasionRuntime.invasionId(event.newTarget) == id) event.newTarget = null
    }

    @SubscribeEvent
    fun onGrief(event: net.minecraftforge.event.entity.EntityMobGriefingEvent) {
        if (event.entity is net.minecraft.world.entity.monster.EnderMan && InvasionRuntime.invasionId(event.entity) != null)
            event.result = net.minecraftforge.eventbus.api.Event.Result.DENY
    }

    @SubscribeEvent
    fun onHarnessAttack(event: net.minecraftforge.event.entity.living.LivingAttackEvent) {
        val source = event.source.entity as? Mob
        val id = InvasionRuntime.invasionId(source)
        if (source != null && id != null && (IncursionCombat.withdrawing(source) || InvasionRuntime.invasionId(event.entity) == id)) {
            event.isCanceled = true
            return
        }
        val player = event.entity as? ServerPlayer ?: return
        if (!event.source.`is`(net.minecraft.tags.DamageTypeTags.BYPASSES_INVULNERABILITY) &&
            CampaignHarnessCommands.isProtected(player)) event.isCanceled = true
    }

    @SubscribeEvent
    fun onLivingHurt(event: LivingHurtEvent) {
        val victimId = InvasionRuntime.invasionId(event.entity)
        val attackerId = InvasionRuntime.invasionId(event.source.entity)
        val attacker = event.source.directEntity as? Mob
        if (attackerId != null && attacker != null && IncursionCombat.id(attacker) == IncursionUnit.SKIRMISHER.id)
            event.amount = 6f
        if (victimId == null && attackerId == null) {
            (event.source.entity as? Mob)?.takeIf { it.target === event.entity }?.let(CampaignHuntGoal::recordAttack)
            return
        }
        val server = (event.entity.level() as? net.minecraft.server.level.ServerLevel)?.server ?: return
        val data = PillagerWorldData.get(server)
        if (data.isReadOnly()) return
        (event.source.entity as? Mob)?.takeIf { it.target === event.entity &&
            (attackerId == null || !data.isQuarantined(attackerId)) }?.let(CampaignHuntGoal::recordAttack)
        victimId?.takeUnless(data::isQuarantined)?.let { recordCombat(server, data, it, event.source.entity as? ServerPlayer) }
        attackerId?.takeUnless(data::isQuarantined)?.let { recordCombat(server, data, it, event.entity as? ServerPlayer) }
        (event.entity as? Mob)?.takeIf { victimId != null && !data.isQuarantined(victimId) }
            ?.let { InvasionRuntime.recordScoutHit(it, event.source.entity) }
    }

    private fun recordCombat(server: MinecraftServer, data: PillagerWorldData, id: String, player: ServerPlayer?) {
        if (id.startsWith("debug:")) CampaignDebug.combat(id)
        else if (data.hasInvasion(id)) journal(server).combat(id, player?.stringUUID)
    }

    @SubscribeEvent
    fun onLivingTick(event: LivingEvent.LivingTickEvent) {
        val mob = event.entity as? Mob ?: return
        val invasion = InvasionRuntime.invasionId(mob) ?: return
        val server = (mob.level() as? net.minecraft.server.level.ServerLevel)?.server ?: return
        if (!PillagerWorldData.get(server).isQuarantined(invasion)) {
            if (!IncursionCombat.tick(mob, mob.level() as net.minecraft.server.level.ServerLevel, invasion))
                InvasionRuntime.maintainTarget(mob)
            if (mob.isAlive && InvasionRuntime.memberId(mob) != null)
                com.goodcontent.pillagerscouts.system.CampaignTraceBridge.observeMember(mob)
        }
    }

    @SubscribeEvent
    fun onEntityJoin(event: EntityJoinLevelEvent) {
        if (event.level.isClientSide) return
        ((event.entity as? Projectile)?.owner as? Mob)?.let { owner ->
            if (IncursionCombat.withdrawing(owner) && event.entity !is net.minecraft.world.entity.projectile.ThrownPotion) {
                event.isCanceled = true
                return
            }
            CampaignHuntGoal.recordAttack(owner)
        }
        val mob = event.entity as? Mob ?: return
        val invasionId = InvasionRuntime.invasionId(mob) ?: return
        val server = event.level.server ?: return
        val data = PillagerWorldData.get(server)
        // An unreadable save, or a quarantined encounter, is not evidence that its mobs are stale.
        if (data.isQuarantined(invasionId)) return
        val member = InvasionRuntime.memberId(mob)
        val eligible = if (invasionId.startsWith("debug:"))
            CampaignDebug.invasion(invasionId)?.acceptsMaterializedEntity(member, mob.stringUUID) == true
        else data.acceptsMaterializedEntity(invasionId, member, mob.stringUUID)
        if (!eligible) {
            // Join fires before the entity receives its world-removal callback. Discard alone
            // would still let Forge register and track an already-removed, unticking ghost.
            event.isCanceled = true
            mob.discard()
        } else InvasionRuntime.installCombatGoal(mob)
    }

    @SubscribeEvent
    fun onRegisterCommands(event: RegisterCommandsEvent) {
        val root = Commands.literal("pillager_scouts").requires { it.hasPermission(2) }
            .executes { help(it.source) }
            .then(Commands.literal("help").executes { help(it.source) })
            .then(Commands.literal("list").executes { list(it.source) })
            .then(Commands.literal("gauntlet").executes { control(it.source, it.source.playerOrException, "gauntlet") })
            .then(Commands.literal("force")
                .executes { force(it.source, null, EncounterKind.ASSAULT) }
                .then(Commands.literal("scout")
                    .executes { force(it.source, null, EncounterKind.SCOUT) }
                    .then(Commands.argument("player", StringArgumentType.word())
                        .executes { force(it.source, StringArgumentType.getString(it, "player"), EncounterKind.SCOUT) }))
                .then(Commands.literal("assault")
                    .executes { force(it.source, null, EncounterKind.ASSAULT) }
                    .then(Commands.argument("player", StringArgumentType.word())
                        .executes { force(it.source, StringArgumentType.getString(it, "player"), EncounterKind.ASSAULT) })))
            .then(Commands.literal("reset")
                .executes { reset(it.source, null) }
                .then(Commands.argument("player", StringArgumentType.word()).executes { reset(it.source, StringArgumentType.getString(it, "player")) }))
            .then(Commands.literal("export_runtime_spec").executes { exportSpec(it.source) })
        for (action in listOf("status", "inspect", "start", "pause", "resume", "advance", "stop")) {
            root.then(Commands.literal(action).executes { control(it.source, it.source.playerOrException, action) }
                .then(Commands.argument("player", EntityArgument.player())
                    .executes { control(it.source, EntityArgument.getPlayer(it, "player"), action) }))
        }
        if (CampaignHarnessCommands.enabled()) root.then(CampaignHarnessCommands.register())
        event.dispatcher.register(root)
    }

    private fun help(source: CommandSourceStack): Int {
        source.sendSuccess({ Component.literal("/pillager_scouts list | status [player] | inspect [player]\n" +
            "start [player]: one routed debug assault. gauntlet: self, ~2 minute escalation.\n" +
            "pause | resume | advance | stop [player]: debug timers only. Live mobs still attack.\n" +
            "Use a disposable world: players, pets and traders can die.\n" +
            "Live controls: force scout|assault [player], reset [player] (omission resets ALL), export_runtime_spec") }, false)
        return Command.SINGLE_SUCCESS
    }

    private fun control(source: CommandSourceStack, player: ServerPlayer, action: String): Int {
        if (action == "status") return status(source, player)
        if (action == "inspect") return inspect(source, player)
        if (rejectReadOnly(source)) return 0
        val failure = CampaignDebug.control(player, action)
        if (failure != null) { source.sendFailure(Component.literal(failure)); return 0 }
        source.sendSuccess({ Component.literal("Campaign debug $action: ${player.scoreboardName}") }, true)
        return Command.SINGLE_SUCCESS
    }

    private fun list(source: CommandSourceStack): Int {
        val online = source.server.playerList.players.associate { it.uuid.toString() to it.scoreboardName }
        val lines = PillagerWorldData.get(source.server).snapshot().tracks.values.mapNotNull { it.invasion }.map {
            "encounter=${it.invasionId} phase=${it.phase} participants=${it.participantPlayerIds.map { id -> online[id] ?: id }}"
        } + CampaignDebug.runs().map {
            "debug=${it.mode} id=${it.id} player=${online[it.playerId] ?: it.playerId} phase=${it.track.invasion?.phase ?: "scheduled"}"
        }
        source.sendSuccess({ Component.literal("Campaigns: ${lines.size} encounters/runs") }, false)
        lines.forEach { line -> source.sendSuccess({ Component.literal(line) }, false) }
        return Command.SINGLE_SUCCESS
    }

    private fun eligibility(player: ServerPlayer, run: CampaignDebugRun?): String {
        val observed = observePlayer(player)
        val effective = run?.observe(observed) ?: observed
        val blocker = when {
            !PillagerCampaignsConfig.enabled.get() -> "disabled"
            PillagerWorldData.get(player.server).isReadOnly() -> "unreadable_campaign_save"
            run?.paused == true -> "paused"
            !effective.physicallyAvailable -> "dead"
            !effective.eligible -> "requires_survival_overworld"
            !effective.surfaceEligible -> "below_surface"
            !effective.regionFamiliar -> "regional_presence"
            else -> "none"
        }
        return "debug=${run?.mode ?: "none"} blocker=$blocker familiar=${observed.regionFamiliar} effective_familiar=${effective.regionFamiliar}"
    }

    private fun status(source: CommandSourceStack, player: ServerPlayer): Int {
        val id = player.uuid.toString()
        val snapshot = PillagerWorldData.get(source.server).snapshot()
        val run = CampaignDebug.forPlayer(id)
        val track = run?.track ?: snapshot.tracks[id]
        val message = if (track == null) "pressure=uninitialized" else buildString {
            val scout = if (run == null) track.nextScoutEligibleTick.toString() else "disabled"
            append("eligible_ticks=${track.eligibleTicks} next_scout=$scout next_assault=${track.nextAssaultEligibleTick} assault_intensity=${track.assaultIntensity}")
            (run?.track?.invasion ?: snapshot.invasionFor(id))?.let {
                val journeyPercent = if (it.strategicJourneyTotalMilliBlocks <= 0L) 0L else
                    (it.strategicTravelMilliBlocks * 100L / it.strategicJourneyTotalMilliBlocks).coerceIn(0L, 100L)
                append(" warned=${it.warningIssued} arrival_tick=${it.scheduledArrivalEligibleTick} owner=${it.targetPlayerId}")
                append(" encounter=${it.invasionId} force=${it.force.name.lowercase()} kind=${it.kind.name.lowercase()} phase=${it.phase.name.lowercase()} wave=${it.currentWave + 1}/${it.waves.size} intensity=${it.intensity} members=${it.members.size} virtual_progress=${journeyPercent}% local_approach_ticks=${it.localApproachTicks} route_failure=${it.lastRouteFailure} departure_attempt=${it.departureAttempt} origin=${it.strategicOrigin} position=${it.strategicPosition} frontier=${it.strategicFrontier.name.lowercase()} route_checked_tick=${it.routeCheckedAtTick}")
            }
        }
        source.sendSuccess({ Component.literal("$message ${eligibility(player, run)}") }, false)
        return Command.SINGLE_SUCCESS
    }

    private fun force(source: CommandSourceStack, name: String?, kind: EncounterKind): Int {
        if (rejectReadOnly(source)) return 0
        val player = target(source, name)
        if (player == null) { source.sendFailure(Component.literal("Player is not online")); return 0 }
        val observation = observePlayer(player)
        if (!observation.eligible || !observation.surfaceEligible || !observation.physicallyAvailable || !observation.regionFamiliar) {
            source.sendFailure(Component.literal("Cannot force a campaign: ${player.scoreboardName} must be alive, near the Overworld surface in Survival, with 30 minutes of accumulated regional presence"))
            return 0
        }
        val data = PillagerWorldData.get(source.server)
        val spec = InvasionRoster.runtimeSpec(source.server)
        val before = data.snapshot()
        val existing = before.tracks[player.uuid.toString()]
        if (existing?.invasion != null || existing?.joinedInvasionId != null || CampaignDebug.forPlayer(player.uuid.toString()) != null) {
            source.sendFailure(Component.literal("Cannot force a campaign: ${player.scoreboardName} already belongs to an active encounter"))
            return 0
        }
        advance(source.server, 0L,
            listOf(DirectorCommand.Force(player.uuid.toString(), kind, expediteTravel = true)),
            playersOverride = listOf(observation))
        val created = data.snapshot().tracks[player.uuid.toString()]?.invasion
        if (created?.kind != kind) {
            if (created == null) data.restoreSnapshot(before, spec)
            source.sendFailure(Component.literal("Cannot force a campaign: the Director did not create the requested encounter kind"))
            return 0
        }
        advance(source.server, 0L, playersOverride = listOf(observation))
        source.sendSuccess({ Component.literal("Queued ${kind.name.lowercase()} ${created.invasionId} for ${player.scoreboardName}; validating the full route before spawning") }, true)
        return Command.SINGLE_SUCCESS
    }

    private fun inspect(source: CommandSourceStack, player: ServerPlayer): Int {
        val id = player.uuid.toString()
        val snapshot = PillagerWorldData.get(source.server).snapshot()
        val run = CampaignDebug.forPlayer(id)
        val invasion = run?.track?.invasion ?: snapshot.invasionFor(id)
        if (invasion == null) {
            source.sendSuccess({ Component.literal("campaign_inspect player=${player.scoreboardName} encounter=none ${eligibility(player, run)}") }, false)
            return Command.SINGLE_SUCCESS
        }
        val live = InvasionRuntime.liveMembers(source.server, invasion.invasionId)
        val roster = live.mapNotNull { net.minecraftforge.registries.ForgeRegistries.ENTITY_TYPES.getKey(it.type)?.toString() }
            .groupingBy { it }.eachCount().toSortedMap()
            .entries.joinToString(",") { "${it.key}=${it.value}" }
        val targeted = live.count { it.persistentData.hasUUID(InvasionRuntime.TARGET_TAG) &&
            it.persistentData.getUUID(InvasionRuntime.TARGET_TAG) == player.uuid && it.target === player }
        val provenanced = live.count { it.persistentData.getString(InvasionRuntime.INVASION_TAG) == invasion.invasionId &&
            it.persistentData.getString(InvasionRuntime.MEMBER_TAG).isNotBlank() }
        source.sendSuccess({ Component.literal(
            "campaign_inspect player=${player.scoreboardName} encounter=${invasion.invasionId} kind=${invasion.kind.name.lowercase()} phase=${invasion.phase.name.lowercase()} wave=${invasion.currentWave + 1}/${invasion.waves.size} planned=${invasion.waves[invasion.currentWave].members.size} queued=${invasion.waves[invasion.currentWave].queuedMembers} materialized=${invasion.waves[invasion.currentWave].materializedMembers} live=${live.size} targeted=$targeted provenanced=$provenanced virtual_travel=${invasion.strategicTravelMilliBlocks}/${invasion.strategicJourneyTotalMilliBlocks} local_approach_ticks=${invasion.localApproachTicks} route_failure=${invasion.lastRouteFailure} frontier=${invasion.strategicFrontier.name.lowercase()} origin=${invasion.strategicOrigin} anchor=${invasion.anchor} validated_anchor=${invasion.validatedAnchor} path_proof_pending=${invasion.anchor != invasion.validatedAnchor} roster=[$roster]" +
                " owner=${invasion.targetPlayerId} participants=${invasion.participantPlayerIds} warned=${invasion.warningIssued}" +
                " tick=${run?.tick ?: snapshot.tick} wave_started=${invasion.waves[invasion.currentWave].startedTick}" +
                " next_packet=${invasion.nextPacketTick} ${eligibility(player, run)}") }, false)
        return Command.SINGLE_SUCCESS
    }

    private fun rejectReadOnly(source: CommandSourceStack): Boolean {
        if (!PillagerWorldData.get(source.server).isReadOnly()) return false
        source.sendFailure(Component.literal("Campaigns are suspended: unreadable saved data was retained for recovery."))
        return true
    }

    private fun reset(source: CommandSourceStack, name: String?): Int {
        if (rejectReadOnly(source)) return 0
        val snapshot = PillagerWorldData.get(source.server).snapshot()
        val playerId = name?.let { source.server.playerList.getPlayerByName(it)?.uuid?.toString() }
        if (name != null && playerId == null) { source.sendFailure(Component.literal("Player is not online")); return 0 }
        val affected = if (playerId == null) snapshot.tracks.values.mapNotNull { it.invasion?.invasionId }
            else listOfNotNull(snapshot.invasionFor(playerId)?.invasionId)
        affected.distinct().forEach { id ->
            nextStrategicRouteAttempt.remove(id)
            VirtualCampaignRouting.discard(id)
            InvasionRuntime.retire(source.server, id)
        }
        advance(source.server, 0L, listOf(DirectorCommand.Reset(playerId)), playersOverride = emptyList())
        source.sendSuccess({ Component.literal(if (playerId == null) "Reset all invasion pressure" else "Reset invasion pressure for $name") }, true)
        return Command.SINGLE_SUCCESS
    }

    private fun exportSpec(source: CommandSourceStack): Int {
        val directory = source.server.getWorldPath(LevelResource.ROOT).resolve("pillager_scouts/exports")
        Files.createDirectories(directory)
        val target = directory.resolve("invasion-runtime-spec.json")
        val temporary = directory.resolve("invasion-runtime-spec.json.tmp")
        Files.writeString(temporary, Json { prettyPrint = true; encodeDefaults = true }.encodeToString(InvasionRoster.runtimeSpec(source.server)))
        runCatching { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
            .getOrElse { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING) }
        source.sendSuccess({ Component.literal("Exported $target") }, true)
        return Command.SINGLE_SUCCESS
    }

    private fun target(source: CommandSourceStack, name: String?): ServerPlayer? =
        if (name != null) source.server.playerList.getPlayerByName(name) else source.player
}
