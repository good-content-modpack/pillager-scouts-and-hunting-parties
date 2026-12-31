package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagerscouts.PillagerCampaignsMod
import com.goodcontent.pillagerscouts.CampaignDebug
import com.goodcontent.pillagerscouts.PillagerCampaignsConfig
import com.goodcontent.pillagerscouts.core.InvasionRules
import com.goodcontent.pillagerscouts.core.BlockPoint
import com.goodcontent.pillagerscouts.core.DirectorEffect
import com.goodcontent.pillagerscouts.core.EffectKind
import com.goodcontent.pillagerscouts.core.EffectResult
import com.goodcontent.pillagerscouts.data.PillagerWorldData
import com.goodcontent.hudnotifications.GameplayNotice
import com.goodcontent.hudnotifications.GameplayNotices
import com.goodcontent.hudnotifications.NoticeTheme
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.sounds.SoundSource
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.Mob
import net.minecraft.world.entity.MobSpawnType
import net.minecraft.world.entity.SpawnGroupData
import net.minecraft.world.entity.ambient.AmbientCreature
import net.minecraft.world.entity.animal.Animal
import net.minecraft.world.entity.animal.WaterAnimal
import net.minecraft.world.entity.npc.WanderingTrader
import net.minecraft.world.entity.monster.PatrollingMonster
import net.minecraft.world.entity.monster.Pillager
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.GameType
import net.minecraft.world.level.Level
import net.minecraftforge.registries.ForgeRegistries
import net.minecraftforge.fml.ModList
import java.util.Collections
import java.util.WeakHashMap

internal enum class CampaignTargetAvailability { LIVE_SAME_LEVEL, DEAD, ABSENT, DIFFERENT_LEVEL, INELIGIBLE_MODE }

internal object CampaignTargetPolicy {
    fun mayPursue(availability: CampaignTargetAvailability): Boolean =
        availability == CampaignTargetAvailability.LIVE_SAME_LEVEL

    fun recentHit(now: Long, hitTick: Long): Boolean = now >= hitTick && now - hitTick < 200L

    fun eligible(mob: Mob, target: LivingEntity): Boolean = target.isAlive && target.level() === mob.level() &&
        (target !is ServerPlayer || target.gameMode.gameModeForPlayer == GameType.SURVIVAL)

    fun eligibleForGroup(player: ServerPlayer, primary: ServerPlayer): Boolean =
        player.isAlive && player.serverLevel() === primary.serverLevel() &&
            player.gameMode.gameModeForPlayer == GameType.SURVIVAL && player.distanceToSqr(primary) <= 16 * 16

    fun mayRetaliate(eligible: Boolean, attackable: Boolean, allied: Boolean): Boolean = eligible && attackable && !allied

    fun mayRetaliate(mob: Mob, target: LivingEntity): Boolean = eligible(mob, target) &&
        mayRetaliate(true, mob.canAttack(target), mob.isAlliedTo(target))
}

object InvasionRuntime {
    private val spawnBudgets = Collections.synchronizedMap(WeakHashMap<MinecraftServer, CampaignCommitBudget>())
    private fun budget(server: MinecraftServer) = spawnBudgets.computeIfAbsent(server) { CampaignCommitBudget() }
    private val inFlight = Collections.synchronizedMap(WeakHashMap<MinecraftServer, MutableSet<String>>())
    const val INVASION_TAG = "PillagerCampaignsInvasion"
    const val MEMBER_TAG = "PillagerCampaignsMember"
    const val TARGET_TAG = "PillagerCampaignsTarget"
    const val KIND_TAG = "PillagerCampaignsKind"
    const val WAVE_TAG = "PillagerCampaignsWave"
    private const val SUPPRESS_TAG = "IncursionSuppressionTarget"
    private val suppressionShooters = com.goodcontent.pillagerscouts.core.IncursionUnit.entries
        .filter { it.role == com.goodcontent.pillagerscouts.core.RecruitRole.RANGED }.mapTo(hashSetOf()) { it.id }
    private const val LAST_ATTACKER_TAG = "PillagerCampaignsLastAttacker"
    private const val LAST_HIT_TICK_TAG = "PillagerCampaignsLastHitTick"

    fun execute(server: MinecraftServer, effects: List<DirectorEffect>,
                rules: InvasionRules = PillagerCampaignsConfig.rules(),
                acknowledge: (List<EffectResult>) -> Unit = {}): List<EffectResult> {
        val notifications = mutableListOf<() -> Unit>()
        val results = effects.mapNotNull { effect ->
            when (effect.kind) {
                EffectKind.WARN -> EffectResult(effect.effectId, warn(server, effect))
                EffectKind.MATERIALIZE -> {
                    val successful = materializeConnected(server, effect, rules, notifications) ?: return@mapNotNull null
                    if (successful && effect.announceWave && !effect.silentArrival) notifications += { announceWave(server, effect) }
                    EffectResult(effect.effectId, successful)
                }
                EffectKind.RETIRE -> EffectResult(effect.effectId, retire(server, effect.invasionId))
            }
        }
        completeCampaignEffects(results, notifications, acknowledge, ::notificationFailure)
        return results
    }

    private fun notificationFailure(failure: RuntimeException) {
        warnDiagnostic {
            PillagerCampaignsMod.LOGGER.warn("Campaign notification failed after packet handling ({}).", failure.javaClass.simpleName)
        }
    }

    private fun warn(server: MinecraftServer, effect: DirectorEffect): Boolean {
        val recipients = warningPlayerIds(effect).mapNotNull { player(server, it) }.filter { recipient ->
            recipient.isAlive && recipient.gameMode.gameModeForPlayer == GameType.SURVIVAL &&
                (effect.anchor != null || (recipient.serverLevel() === server.overworld() && LoadedSpawnChecks.isNearSurface(recipient)))
        }
        var delivered = false
        recipients.forEach { player ->
            try {
                val local = effect.anchor?.let { site ->
                    player.serverLevel() === server.overworld() && player.chunkPosition().getChessboardDistance(
                        net.minecraft.world.level.ChunkPos(site.x shr 4, site.z shr 4)) <= server.playerList.simulationDistance
                } ?: true
                val title = if (local) "${effect.force.label} are marching towards you"
                    else "${effect.force.label} are marching towards somewhere you frequent"
                GameplayNotices.send(player, GameplayNotice("campaign:${effect.invasionId}:warning", NoticeTheme.COMBAT,
                    Component.literal(title), Component.literal(
                        when {
                            effect.invasionId.startsWith("debug:") -> "Debug assault approaching."
                            effect.abbreviatedWarning -> "An expedited assault is approaching."
                            else -> "You have two minutes."
                        })))
                delivered = true
                player.playNotifySound(SoundEvents.RAID_HORN.get(), SoundSource.HOSTILE, 1.1f, 0.85f)
            } catch (failure: RuntimeException) {
                notificationFailure(failure)
            }
        }
        return delivered
    }

    private fun announceWave(server: MinecraftServer, effect: DirectorEffect) {
        val message = if (effect.encounterKind == com.goodcontent.pillagerscouts.core.EncounterKind.ASSAULT)
            "${effect.force.singular} assault wave ${effect.waveIndex + 1}/3 has arrived."
        else "${effect.force.label} have sent a hunting party."
        warningPlayerIds(effect).mapNotNull { player(server, it) }.forEach { recipient ->
            recipient.playNotifySound(SoundEvents.RAID_HORN.get(), SoundSource.HOSTILE, 0.85f, 1.05f)
            GameplayNotices.send(recipient, GameplayNotice("campaign:${effect.invasionId}:wave:${effect.waveIndex}",
                NoticeTheme.COMBAT, Component.literal(message), Component.literal("Defend your position.")))
        }
    }

    internal fun victory(server: MinecraftServer, invasion: com.goodcontent.pillagerscouts.core.InvasionState,
                         withdrawal: Boolean) {
        val text = if (withdrawal) "${invasion.force.label} are withdrawing."
            else "${invasion.force.singular} ${if (invasion.hunt == null) "assault" else "hunting party"} defeated."
        (invasion.ambushTarget?.let { listOf(it) } ?: invasion.participantPlayerIds).forEach { id ->
            val recipient = player(server, id) ?: return@forEach
            try {
                GameplayNotices.send(recipient, GameplayNotice("campaign:${invasion.invasionId}:victory", NoticeTheme.COMBAT,
                    Component.literal(text), Component.literal(if (withdrawal) "Victory. Pursuit is optional." else "Position defended.")))
            } catch (failure: RuntimeException) { notificationFailure(failure) }
        }
    }

    internal fun warningPlayerIds(effect: DirectorEffect): List<String> =
        (listOf(effect.playerId) + effect.participantPlayerIds).distinct()

    /** Null keeps the existing pending packet until nonblocking witness reads complete. */
    private fun materializeConnected(server: MinecraftServer, effect: DirectorEffect, rules: InvasionRules,
                                     notifications: MutableList<() -> Unit>): Boolean? {
        val level = server.overworld()
        val deployed = !effect.invasionId.startsWith("debug:") &&
            PillagerWorldData.get(server).invasionSnapshot(effect.invasionId)?.ambushTarget == effect.playerId
        val targetId = if (deployed) effect.playerId else VirtualCampaignRouting.targetId(effect.invasionId)
            ?: return rejected(level, effect, "virtual_proof_missing")
        val target = player(server, targetId) ?: return null
        if (!spawnTargetEligible(level, target, effect.invasionId)) return null
        val livePosition = BlockPoint(target.level().dimension().location().toString(), target.blockX, target.blockY, target.blockZ)
        return when (VirtualCampaignRouting.admission(level, effect.invasionId, effect.anchor, livePosition, deployed)) {
            VirtualCampaignRouting.Admission.WAIT -> null
            VirtualCampaignRouting.Admission.REJECT -> rejected(level, effect, "virtual_proof_invalid_at_insertion")
            VirtualCampaignRouting.Admission.READY -> materialize(level, target, effect, rules, notifications)
        }
    }

    internal fun materializeAgainst(
        level: ServerLevel,
        target: ServerPlayer,
        effect: DirectorEffect,
        commits: CampaignCommitBudget = budget(level.server),
        tick: Long = level.server.overworld().gameTime,
    ): Boolean {
        val notifications = mutableListOf<() -> Unit>()
        val result = materialize(level, target, effect, PillagerCampaignsConfig.rules(), notifications, commits, tick)
        completeCampaignEffects(emptyList(), notifications, {}, ::notificationFailure)
        return result == true
    }

    private fun spawnTargetEligible(level: ServerLevel, target: ServerPlayer, invasionId: String): Boolean =
        target.serverLevel() === level && freshTargetEligible(target, invasionId) && LoadedSpawnChecks.isNearSurface(target)

    private fun materialize(level: ServerLevel, target: ServerPlayer, effect: DirectorEffect, rules: InvasionRules,
                            notifications: MutableList<() -> Unit>,
                            commits: CampaignCommitBudget = budget(level.server),
                            tick: Long = level.server.overworld().gameTime): Boolean? {
        val active = inFlight.computeIfAbsent(level.server) { mutableSetOf() }
        if (!active.add(effect.invasionId)) return null
        try {
            return materializePacket(level, target, effect, rules, notifications, commits, tick)
        } finally {
            active.remove(effect.invasionId)
        }
    }

    private fun materializePacket(level: ServerLevel, target: ServerPlayer, effect: DirectorEffect, rules: InvasionRules,
                                  notifications: MutableList<() -> Unit>, commits: CampaignCommitBudget, tick: Long): Boolean? {
        val server = level.server
        val data = PillagerWorldData.get(server)
        val debug = effect.invasionId.startsWith("debug:")
        val invasion = if (debug) CampaignDebug.invasion(effect.invasionId) else data.invasionSnapshot(effect.invasionId)
        if (invasion == null || data.isQuarantined(effect.invasionId)) return rejected(level, effect, "missing_campaign_owner")
        fun remember(identities: Map<String, String>): Boolean = if (debug)
            CampaignDebug.invasion(effect.invasionId)?.rememberMaterializedEntities(identities) == true
        else data.rememberMaterializedEntities(effect.invasionId, identities)
        if (!spawnTargetEligible(level, target, effect.invasionId)) return rejected(level, effect, "target_ineligible")
        val anchor = effect.anchor?.takeIf { it.dimension == level.dimension().location().toString() } ?: return false
        val anchorPos = BlockPos(anchor.x, anchor.y, anchor.z)
        val targetPos = target.blockPosition()
        if (!LoadedSpawnChecks.loadedRectangle(level, anchorPos, targetPos)) return rejected(level, effect, "unloaded_approach")
        val requested = effect.members.mapTo(hashSetOf()) { it.memberId }
        val planned = invasion.waves.getOrNull(effect.waveIndex)?.members.orEmpty().mapTo(hashSetOf()) { it.memberId }
        if (requested.size != effect.members.size || !planned.containsAll(requested))
            return rejected(level, effect, "unexpected_packet_members")
        val observations = liveMembers(server, effect.invasionId).mapNotNull { mob ->
            memberId(mob)?.takeIf { it in requested && invasion.acceptsMaterializedEntity(it, mob.stringUUID) }
                ?.let { it to mob.stringUUID }
        }
        val existing = observations.toMap()
        if (existing.size != observations.size || (existing.isNotEmpty() && !remember(existing)))
            return rejected(level, effect, "conflicting_member_identity")
        val missing = effect.members.filter { it.memberId !in existing && !invasion.alreadyMaterialized(it.memberId) }
        if (missing.isEmpty()) return true
        // Resolve the persisted encounter tier rather than inferring it from wave index: later
        // intensity tiers also have a first wave, and retries keep the same saved invasion.
        val firstTier = invasion.intensity == 0
        // Old saved tier-zero waves can still reference an archer from the previous roster.
        // Materialize it as a native-crossbow pillager without changing saved member IDs.
        fun recruitId(member: com.goodcontent.pillagerscouts.core.MemberPlan) =
            if (firstTier && member.recruitId == "takesapillage:archer") "minecraft:pillager" else member.recruitId

        val types = missing.map { ForgeRegistries.ENTITY_TYPES.getValue(ResourceLocation(recruitId(it)))
            ?: return rejected(level, effect, "missing_provider") }
        val occupied = mutableListOf<net.minecraft.world.phys.AABB>()
        val positions = LoadedSpawnChecks.memberPositions(level, anchorPos, missing.size) { i, pos ->
            val box = types[i].dimensions.makeBoundingBox(pos.x + 0.5, pos.y.toDouble(), pos.z + 0.5)
            if (occupied.any { it.intersects(box) } || !level.isPositionEntityTicking(pos) ||
                !level.worldBorder.isWithinBounds(box) || !level.noCollision(box) || level.containsAnyLiquid(box) ||
                level.getEntitiesOfClass(LivingEntity::class.java, box).isNotEmpty()) false
            else { occupied += box; true }
        }
        if (positions.size != missing.size) return rejected(level, effect, "insufficient_positions")
        // Suppress the defending group, not just its owner. Keep the original target
        // tag as fallback and never recruit bystanders or expose a silent visitor ambush.
        val defenders = if (effect.encounterKind == com.goodcontent.pillagerscouts.core.EncounterKind.ASSAULT &&
            effect.waveIndex == 0 && !invasion.silentAmbush && target.stringUUID in invasion.participantPlayerIds)
            invasion.participantPlayerIds.filter { it != target.stringUUID }.mapNotNull { player(server, it) }
                .filter { CampaignTargetPolicy.eligibleForGroup(it, target) } else emptyList()
        val joined = mutableListOf<Mob>()
        fun insert() = insertCampaignPacket(missing.zip(positions),
            create = { (member, _) ->
                val id = ResourceLocation.tryParse(recruitId(member))
                if (id == null || !ForgeRegistries.ENTITY_TYPES.containsKey(id)) null
                else ForgeRegistries.ENTITY_TYPES.getValue(id)?.create(level) as? Mob
            },
            prepare = prepare@{ (member, pos), mob ->
                mob.moveTo(pos.x + 0.5, pos.y.toDouble(), pos.z + 0.5, level.random.nextFloat() * 360f, 0f)
                if (!exactCandidate(level, mob, pos)) return@prepare false
                mob.finalizeSpawn(level, level.getCurrentDifficultyAt(pos), MobSpawnType.EVENT,
                    null as SpawnGroupData?, null as CompoundTag?)
                if (!LoadedSpawnChecks.loadedRectangle(level, anchorPos, targetPos)) return@prepare false
                mob.setPersistenceRequired()
                mob.persistentData.putString(INVASION_TAG, effect.invasionId)
                mob.persistentData.putString(MEMBER_TAG, member.memberId)
                mob.persistentData.putUUID(TARGET_TAG, target.uuid)
                mob.persistentData.putString(KIND_TAG, effect.encounterKind.name.lowercase())
                mob.persistentData.putInt(WAVE_TAG, effect.waveIndex)
                if (defenders.isNotEmpty() && member.recruitId in suppressionShooters) {
                    val slot = invasion.waves.first().members.indexOfFirst { it.memberId == member.memberId }
                    if (slot >= 0) defenders.getOrNull(slot % (defenders.size + 1) - 1)?.let {
                        mob.persistentData.putUUID(SUPPRESS_TAG, it.uuid)
                    }
                }
                mob.target = target
                if (firstTier) {
                    // Early recruits use native combat, not randomized TCon materials or
                    // armor inherited from optional recruits' finalizeSpawn equipment.
                    EquipmentSlot.values().filter { it.type == EquipmentSlot.Type.ARMOR || it == EquipmentSlot.OFFHAND }
                        .forEach { mob.setItemSlot(it, ItemStack.EMPTY) }
                    when (recruitId(member)) {
                        "minecraft:pillager" -> mob.setItemSlot(EquipmentSlot.MAINHAND, ItemStack(Items.CROSSBOW))
                        "takesapillage:skirmisher" -> mob.setItemSlot(EquipmentSlot.MAINHAND, ItemStack(Items.STONE_SWORD))
                    }
                } else if (member.basicCrossbow && mob is Pillager) {
                    mob.setItemSlot(EquipmentSlot.MAINHAND, ItemStack(Items.CROSSBOW))
                } else if (ModList.get().isLoaded("tconstruct")) {
                    optionalCampaignWeapon({ CampaignTconLoadouts.build(mob) }, ::optionalLoadoutFailure)
                        ?.let { (loadout, weapon) -> CampaignTconLoadouts.equip(mob, loadout, weapon) }
                }
                installCombatGoal(mob)
                if (mob is PatrollingMonster) {
                    mob.patrolTarget = targetPos
                    mob.isPatrolLeader = member == effect.members.first()
                }
                true
            },
            approachLoaded = { spawnTargetEligible(level, target, effect.invasionId) &&
                target.blockPosition() == targetPos && LoadedSpawnChecks.loadedRectangle(level, anchorPos, targetPos) },
            insert = { mob -> (exactCandidate(level, mob, mob.blockPosition()) &&
                level.addFreshEntity(mob) && level.getEntity(mob.uuid) === mob).also { if (it) joined += mob } },
            discard = Entity::discard,
        )
        val packet = when (val admission = commits.attempt(tick, missing.size,
            liveCampaignPopulation(server), rules, ::insert)) {
            CampaignAdmission.Wait -> return null
            CampaignAdmission.Oversized -> return rejected(level, effect, "packet_exceeds_current_limits")
            is CampaignAdmission.Completed -> admission.packet
        }
        packet.rejection?.let { reason ->
            packet.error?.let { error ->
                warnDiagnostic {
                    PillagerCampaignsMod.LOGGER.warn("Campaign packet rejected at {} for recruits {} ({}).",
                        reason, missing.map(::recruitId).distinct(), error.javaClass.simpleName)
                }
            }
            return rejected(level, effect, reason)
        }
        if (!remember(joined.associate { it.persistentData.getString(MEMBER_TAG) to it.stringUUID })) {
            // A synchronous listener may have retired the encounter during admission.
            joined.forEach(Entity::discard)
            return rejected(level, effect, "lost_campaign_owner")
        }
        // One approach per arriving wave, not a fresh trail for every rate-limited packet.
        if (effect.announceWave && joined.isNotEmpty()) notifications += {
            CampaignTraceBridge.record(level, effect.invasionId, anchorPos, invasion.force.name)
        }
        notifications += {
            val log = com.goodcontent.pillagerscouts.PlaytestDiagnostics.LOG
            if (log.enabled("materialization")) com.goodcontent.pillagerscouts.diagnostics.FeatureTelemetry.packet(
                log, effect.invasionId, effect.waveIndex, packet.inserted, effect.effectId)
        }
        notifications += {
            net.minecraftforge.common.MinecraftForge.EVENT_BUS.post(
                com.goodcontent.pillagerscouts.api.CampaignMaterializedEvent(target, effect.invasionId, effect.waveIndex, packet.inserted))
        }
        return true
    }

    private fun rejected(level: ServerLevel, effect: DirectorEffect, reason: String): Boolean {
        val log = com.goodcontent.pillagerscouts.PlaytestDiagnostics.LOG
        if (log.enabled("materialization")) com.goodcontent.pillagerscouts.diagnostics.FeatureTelemetry.rejected(log,
            com.goodcontent.pillagerscouts.diagnostics.PlaytestLog.Context.server(level.dimension().location().toString(), level.gameTime),
            effect.invasionId, effect.waveIndex, effect.effectId, reason)
        return false
    }

    internal fun exactCandidate(level: ServerLevel, mob: Mob, pos: BlockPos): Boolean {
        if (level.chunkSource.getChunkNow(pos.x shr 4, pos.z shr 4) == null) return false
        if (!level.worldBorder.isWithinBounds(pos)) return false
        if (!LoadedSpawnChecks.exactColumn(level, pos)) return false
        return level.noCollision(mob)
    }

    fun retire(server: MinecraftServer, invasionId: String): Boolean {
        liveMembers(server, invasionId).forEach(Entity::discard)
        return true
    }

    fun liveMembers(server: MinecraftServer, invasionId: String): List<Mob> = buildList {
        for (level in server.allLevels) for (entity in level.allEntities) {
            if (entity is Mob && entity.persistentData.getString(INVASION_TAG) == invasionId) add(entity)
        }
    }

    fun liveCampaignPopulation(server: MinecraftServer): Int {
        var count = 0
        for (level in server.allLevels) for (entity in level.allEntities) {
            if (entity is Mob && entity.persistentData.contains(INVASION_TAG)) count++
        }
        return count
    }

    fun spawnsLastSecond(server: MinecraftServer): Int = budget(server).recent(server.overworld().gameTime)
    fun clearSpawnBudget(server: MinecraftServer) { spawnBudgets.remove(server) }

    private fun assaultPrey(mob: Mob, level: ServerLevel): LivingEntity? {
        fun eligible(other: LivingEntity): Boolean =
            (other is Animal || other is WaterAnimal || other is AmbientCreature || other is WanderingTrader) &&
                other.isAlive && other.level() === level && mob.canAttack(other) && !mob.isAlliedTo(other) &&
                mob.distanceToSqr(other) <= 32.0 * 32.0

        // Stagger local searches across the party; keep a victim through brief breaks in sight.
        val current = mob.target?.takeIf(::eligible)
        if ((level.gameTime + mob.id) % 20L != 0L) return current
        if (current != null && mob.sensing.hasLineOfSight(current)) return current
        return level.getEntitiesOfClass(LivingEntity::class.java, mob.boundingBox.inflate(32.0), ::eligible)
            .sortedBy { mob.distanceToSqr(it) }.firstOrNull { mob.sensing.hasLineOfSight(it) }
    }

    fun maintainTarget(mob: Mob) {
        val tag = mob.persistentData
        if (!tag.hasUUID(TARGET_TAG)) return
        val level = mob.level() as? ServerLevel ?: return
        if (tag.getString(KIND_TAG) == "assault") {
            val id = tag.getString(INVASION_TAG)
            val pillaging = CampaignDebug.invasion(id)?.pillageUntilTick != null || PillagerWorldData.get(level.server).isPillaging(id)
            // Wave two disrupts exposed assets. Suppression and execution concentrate on the defender.
            val prey = if (pillaging || tag.getInt(WAVE_TAG) == 1) assaultPrey(mob, level) else null
            if (prey != null) {
                if (mob.target !== prey) mob.target = prey
                return
            }
            if (pillaging) {
                mob.target = null
                mob.navigation.stop()
                return
            }
        }
        val target = level.server.playerList.getPlayer(tag.getUUID(TARGET_TAG))
        val availability = when {
            target == null -> CampaignTargetAvailability.ABSENT
            !target.isAlive -> CampaignTargetAvailability.DEAD
            target.serverLevel() !== level -> CampaignTargetAvailability.DIFFERENT_LEVEL
            !CampaignTargetPolicy.eligible(mob, target) -> CampaignTargetAvailability.INELIGIBLE_MODE
            else -> CampaignTargetAvailability.LIVE_SAME_LEVEL
        }
        if (!CampaignTargetPolicy.mayPursue(availability)) {
            mob.target = null
            mob.navigation.stop()
            return
        }
        val attacker = if (tag.getString(KIND_TAG) == "scout" && tag.hasUUID(LAST_ATTACKER_TAG) &&
            tag.contains(LAST_HIT_TICK_TAG) && CampaignTargetPolicy.recentHit(level.gameTime, tag.getLong(LAST_HIT_TICK_TAG))) {
            level.getEntity(tag.getUUID(LAST_ATTACKER_TAG)) as? LivingEntity
        } else null
        val activeAttacker = attacker?.takeIf { CampaignTargetPolicy.mayRetaliate(mob, it) }
        if (activeAttacker == null) {
            tag.remove(LAST_ATTACKER_TAG)
            tag.remove(LAST_HIT_TICK_TAG)
        }
        val defender = if (target != null && tag.hasUUID(SUPPRESS_TAG))
            level.server.playerList.getPlayer(tag.getUUID(SUPPRESS_TAG))?.takeIf {
                CampaignTargetPolicy.eligibleForGroup(it, target) && mob.sensing.hasLineOfSight(it)
            } else null
        val chosen = activeAttacker ?: defender ?: target
        if (mob.target !== chosen) mob.target = chosen
    }

    fun recordScoutHit(mob: Mob, attacker: Entity?) {
        if (mob.persistentData.getString(KIND_TAG) != "scout" || IncursionCombat.withdrawing(mob)) return
        val living = attacker as? LivingEntity ?: return
        if (living is ServerPlayer) PillagerWorldData.get(living.server).hunt(mob.persistentData.getString(INVASION_TAG),
            contact = true)?.resisted = true
        if (!CampaignTargetPolicy.mayRetaliate(mob, living)) return
        mob.persistentData.putUUID(LAST_ATTACKER_TAG, living.uuid)
        mob.persistentData.putLong(LAST_HIT_TICK_TAG, mob.level().gameTime)
        mob.target = living
    }

    fun installCombatGoal(mob: Mob) {
        if (invasionId(mob) != null) IncursionCombat.install(mob)
        if (IncursionCombat.escaping(mob)) return
        if (mob.goalSelector.availableGoals.none { it.goal is CampaignHuntGoal }) {
            // Dormant while native combat makes progress; temporary MOVE ownership on a stall.
            mob.goalSelector.addGoal(0, CampaignHuntGoal(mob))
        }
        if (mob !is Pillager || !ModList.get().isLoaded("tconstruct") ||
            mob.mainHandItem.item != ForgeRegistries.ITEMS.getValue(ResourceLocation("tconstruct:crossbow"))) return
        if (mob.goalSelector.availableGoals.none { it.goal is CampaignTconCrossbowGoal }) {
            // TConstruct's launcher extends ProjectileWeaponItem, so vanilla's
            // CrossbowAttackGoal also claims MOVE/LOOK at priority 2. Give our
            // compatible firing goal precedence or vanilla consumes the slot.
            mob.goalSelector.addGoal(1, CampaignTconCrossbowGoal(mob))
        }
    }

    fun invasionId(entity: Entity?): String? =
        (entity as? Mob)?.persistentData?.getString(INVASION_TAG)?.takeIf(String::isNotBlank)
    fun memberId(entity: Entity?): String? =
        (entity as? Mob)?.persistentData?.getString(MEMBER_TAG)?.takeIf(String::isNotBlank)

    internal fun freshTargetEligible(player: ServerPlayer, invasionId: String? = null): Boolean {
        if (!player.isAlive || player.gameMode.gameModeForPlayer != GameType.SURVIVAL ||
            player.serverLevel().dimension() != Level.OVERWORLD) return false
        val run = CampaignDebug.forPlayer(player.uuid.toString())
        if (run != null && run.id == invasionId && run.familiar(BlockPoint(Level.OVERWORLD.location().toString(),
                player.blockX, player.blockY, player.blockZ))) return true
        // Familiarity is required to initiate an invasion, not to be ambushed by an existing one.
        if (invasionId != null && PillagerWorldData.get(player.server).invasionSnapshot(invasionId)?.ambushTarget == player.stringUUID) return true
        return com.goodcontent.pillagerscouts.PillagerCampaignsEvents.regionFamiliar(player)
    }

    private val loadoutWarning = java.util.concurrent.atomic.AtomicBoolean()

    private fun optionalLoadoutFailure(error: Throwable) {
        if (loadoutWarning.compareAndSet(false, true)) {
            warnDiagnostic {
                PillagerCampaignsMod.LOGGER.warn("Optional TConstruct campaign loadout unavailable ({}); keeping native equipment.",
                    error.javaClass.simpleName)
            }
        }
    }

    private inline fun warnDiagnostic(write: () -> Unit) {
        try { write() } catch (_: RuntimeException) { /* Diagnostics never own packet outcomes. */ }
    }

    private fun player(server: MinecraftServer, playerId: String): ServerPlayer? =
        runCatching { java.util.UUID.fromString(playerId) }.getOrNull()?.let(server.playerList::getPlayer)
}
