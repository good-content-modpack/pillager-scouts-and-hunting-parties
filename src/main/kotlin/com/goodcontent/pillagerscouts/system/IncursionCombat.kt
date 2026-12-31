package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagerscouts.core.HuntingParty
import com.goodcontent.pillagerscouts.core.IncursionForce
import com.goodcontent.pillagerscouts.core.IncursionUnit
import com.goodcontent.pillagerscouts.core.RegionalRoster
import com.goodcontent.pillagerscouts.data.PillagerWorldData
import net.minecraft.core.BlockPos
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.sounds.SoundSource
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.effect.MobEffects
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.Mob
import net.minecraft.world.entity.PathfinderMob
import net.minecraft.world.entity.ai.goal.MeleeAttackGoal
import net.minecraft.world.entity.monster.EnderMan
import net.minecraft.world.entity.npc.WanderingTrader
import net.minecraft.world.entity.projectile.ThrownPotion
import net.minecraft.world.entity.raid.Raider
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.alchemy.PotionUtils
import net.minecraftforge.registries.ForgeRegistries
import net.minecraft.world.phys.Vec3
import java.util.UUID
import java.util.WeakHashMap
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Only attached to validated campaign members. Ordinary provider mobs keep their own AI. */
internal object IncursionCombat {
    private const val FLEE = "IncursionWithdrawing"
    private const val NEXT_MOVE = "IncursionEscapeStep"
    private const val NEXT_STRIKE = "IncursionNextStrike"
    private const val HEADING = "IncursionEscapeHeading"
    // Stable packet member indices give even the smallest party three distinct exits.
    private val scatter = floatArrayOf(0f, -0.8f, 0.8f, -1.2f, 1.2f, -0.4f, 0.4f)
    const val FORCE = "IncursionForce"

    fun id(mob: Mob) = ForgeRegistries.ENTITY_TYPES.getKey(mob.type).toString()
    fun force(mob: Mob) = RegionalRoster.forceOf(id(mob))
    fun escaping(mob: Mob) = mob.persistentData.getBoolean(FLEE)

    // The director breaks contact at server tick END. A projectile may tick before its
    // owner has received the next living tick (and thus before its per-mob flag exists).
    fun withdrawing(mob: Mob): Boolean {
        if (escaping(mob)) return true
        val id = InvasionRuntime.invasionId(mob) ?: return false
        if (mob.persistentData.getString(InvasionRuntime.KIND_TAG) != "scout") return false
        val level = mob.level() as? ServerLevel ?: return false
        return PillagerWorldData.get(level.server).hunt(id)?.withdrawing == true
    }

    private data class Motion(val tick: Long, val position: Vec3, val dimension: String)
    private val samples = WeakHashMap<ServerPlayer, Motion>()

    // Measure the player's own approach, never the distance gained by a moving thrower.
    // Sample once per five-tick window, shared across the party. Reject teleport jumps.
    private fun pursuing(player: ServerPlayer, mob: Mob, now: Long): Boolean {
        val before = samples[player]
        val dimension = player.level().dimension().location().toString()
        if (before == null || before.dimension != dimension || now - before.tick !in 0L..5L) {
            samples[player] = Motion(now, player.position(), dimension)
            return false
        }
        val motion = player.position().subtract(before.position)
        val toward = mob.position().subtract(before.position)
        val length = toward.horizontalDistance()
        return length > 0 && motion.horizontalDistanceSqr() <= 9 &&
            (motion.x * toward.x + motion.z * toward.z) / length >= 0.15
    }

    // Provider-owned names are not obfuscated. Do not load either optional mod in a vanilla fixture.
    private fun providerTimer(type: String, name: String) = lazy {
        try {
            Class.forName(type).getDeclaredField(name).apply { isAccessible = true }
        } catch (failure: ReflectiveOperationException) {
            com.goodcontent.pillagerscouts.PillagerCampaignsMod.LOGGER.error("Incursion timer unavailable: $type.$name", failure)
            null
        }
    }
    private val laser by providerTimer("com.github.alexthe666.rats.server.entity.monster.RatlanteanRatbot", "rangedAttackCooldownLaser")
    private val teleport by providerTimer("com.Polarice3.Goety.common.entities.neutral.ender.AbstractEnderling", "teleportCool")

    private class SkirmisherAttack(owner: PathfinderMob) : MeleeAttackGoal(owner, 1.1, false) {
        override fun checkAndPerformAttack(enemy: LivingEntity, distance: Double) {
            val now = mob.level().gameTime
            if (now < mob.persistentData.getLong(NEXT_STRIKE) || distance > getAttackReachSqr(enemy) || !isTimeToAttack) return
            mob.persistentData.putLong(NEXT_STRIKE, now + 25)
            super.checkAndPerformAttack(enemy, distance)
        }
    }

    fun install(mob: Mob) {
        mob.persistentData.putString(FORCE, force(mob).name)
        // Vanilla target selectors run after LivingTickEvent and can replace the assigned
        // defender with a trader even before resistance. Keep combat and movement native,
        // but give the encounter exclusive ownership of target selection and retaliation.
        if (mob.persistentData.hasUUID(InvasionRuntime.TARGET_TAG)) {
            mob.targetSelector.removeAllGoals { true }
            // This protected vanilla goal is in the *movement* selector. Its stop() shouts
            // a target to allied raiders and sets them aggressive even if targeting is vetoed.
            if (mob is Raider) mob.goalSelector.removeAllGoals {
                it.javaClass.enclosingClass == Raider::class.java && it.javaClass.simpleName == "HoldGroundAttackGoal"
            }
        }
        if (id(mob) == IncursionUnit.SKIRMISHER.id && mob is PathfinderMob &&
            mob.goalSelector.availableGoals.none { it.goal is SkirmisherAttack }) {
            mob.goalSelector.removeAllGoals { it is MeleeAttackGoal }
            mob.goalSelector.addGoal(4, SkirmisherAttack(mob))
        }
        if (escaping(mob)) disarm(mob)
    }

    fun tick(mob: Mob, level: ServerLevel, invasion: String): Boolean {
        when (id(mob)) {
            IncursionUnit.RATBOT.id -> {
                // Rats sets 40, then decrements in the same aiStep. Only shorten a fresh cycle.
                laser?.let { if (it.getInt(mob) == 39) it.setInt(mob, 23) }
            }
            IncursionUnit.BLASTLING.id, IncursionUnit.SNARELING.id, IncursionUnit.WATCHLING.id ->
                teleport?.setInt(mob, 40) // also inhibits the hide/teleport goal and Snareling's direct randomTeleport
            IncursionUnit.ENDERMAN.id -> if (mob is EnderMan) {
                // Epic Fight can reinstall the direct teleport goal when leaving rage.
                mob.goalSelector.removeAllGoals { it.javaClass.simpleName == "EndermanTeleportMove" }
            }
        }
        if (mob.persistentData.getString(InvasionRuntime.KIND_TAG) != "scout") return false
        val data = PillagerWorldData.get(level.server)
        val party = data.hunt(invasion) ?: return false
        if (!mob.persistentData.hasUUID(InvasionRuntime.TARGET_TAG)) return false
        val player = level.server.playerList.getPlayer(mob.persistentData.getUUID(InvasionRuntime.TARGET_TAG))
        if (party.withdrawing || escaping(mob)) {
            if (!escaping(mob)) disarm(mob)
            // A nearby non-campaign patrol can also shout after this member broke contact.
            if (mob.isAggressive) mob.isAggressive = false
            escape(mob, level, invasion, party, player)
            return true
        }
        if (player == null || !CampaignTargetPolicy.eligible(mob, player)) return false
        if (party.contactAt == null && mob.distanceToSqr(player) <= 256 && mob.sensing.hasLineOfSight(player))
            data.hunt(invasion, contact = true)
        if (!party.resisted) return false
        // A single exposed trader for the entire party, not a new victim on every scan.
        if (party.trader == null && (level.gameTime + mob.id) % 20L == 0L) {
            party.trader = level.getEntitiesOfClass(WanderingTrader::class.java, mob.boundingBox.inflate(24.0)) {
                it.isAlive && !it.isInvisible && mob.canAttack(it) && mob.sensing.hasLineOfSight(it)
            }.minByOrNull { mob.distanceToSqr(it) }?.stringUUID
        }
        val traderId = party.trader ?: return false
        val uuid = try { UUID.fromString(traderId) } catch (_: IllegalArgumentException) { return false }
        val trader = level.getEntity(uuid) as? WanderingTrader ?: return false
        if (!trader.isAlive || trader.isInvisible || !mob.sensing.hasLineOfSight(trader)) return false
        if (mob.target !== trader) mob.target = trader
        return true
    }

    private fun disarm(mob: Mob) {
        mob.persistentData.putBoolean(FLEE, true)
        mob.targetSelector.availableGoals.toList().forEach { mob.targetSelector.removeGoal(it.goal) }
        mob.goalSelector.availableGoals.toList().forEach { mob.goalSelector.removeGoal(it.goal) }
        mob.target = null
        mob.isAggressive = false
        mob.stopUsingItem()
        mob.navigation.stop()
    }

    private fun escape(mob: Mob, level: ServerLevel, invasion: String, party: HuntingParty, player: ServerPlayer?) {
        val now = level.gameTime
        val force = force(mob)
        val threat = player?.takeIf { CampaignTargetPolicy.eligible(mob, it) }
        val pursuer = if (force == IncursionForce.PILLAGERS && now >= party.nextPotion)
            level.players().asSequence().filter {
                CampaignTargetPolicy.eligible(mob, it) && mob.distanceToSqr(it) <= 12 * 12 &&
                    !it.hasEffect(MobEffects.MOVEMENT_SLOWDOWN) && pursuing(it, mob, now) && mob.sensing.hasLineOfSight(it)
            }.minByOrNull { mob.distanceToSqr(it) } else null
        if (pursuer != null) {
            party.nextPotion = now + 80
            val potion = ThrownPotion(level, mob)
            potion.item = PotionUtils.setCustomEffects(ItemStack(Items.SPLASH_POTION),
                listOf(MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, 600, 1)))
            val delta = pursuer.position().subtract(potion.position())
            potion.shoot(delta.x, delta.y + delta.horizontalDistance() * 0.2, delta.z, 0.9f, 2f)
            level.addFreshEntity(potion)
            level.playSound(null, mob.blockPosition(), SoundEvents.SPLASH_POTION_THROW, SoundSource.HOSTILE, 1f, 1f)
        }
        if (now < mob.persistentData.getLong(NEXT_MOVE)) return
        val blink = force == IncursionForce.ENDERLINGS
        val budget = CampaignHuntNavigation.budget(level)
        if (!budget.hasRoom(now)) return
        mob.persistentData.putLong(NEXT_MOVE, now + if (blink) 20 + mob.random.nextInt(21) else 15)
        val range = listOf(12, 8, 4).firstOrNull {
            LoadedSpawnChecks.loadedRectangle(level, mob.blockPosition(), mob.blockPosition(), it + 8)
        } ?: return
        val start = mob.position()
        val delta = threat?.let { start.subtract(it.position()) }
        val tag = mob.persistentData
        // Keep running in the same direction if the pursuer logs out or changes dimension.
        if (delta != null && delta.horizontalDistanceSqr() > 0.01) tag.putDouble(HEADING, atan2(delta.z, delta.x))
        else if (!tag.contains(HEADING)) tag.putDouble(HEADING, atan2(-mob.lookAngle.z, -mob.lookAngle.x))
        val heading = tag.getDouble(HEADING)
        val away = Vec3(cos(heading), 0.0, sin(heading))
        val destination = when (force) {
            IncursionForce.PILLAGERS -> {
                val friends = level.getEntitiesOfClass(Mob::class.java, mob.boundingBox.inflate(24.0)) {
                    it.isAlive && InvasionRuntime.invasionId(it) == invasion
                }
                val leader = friends.minByOrNull { it.stringUUID } ?: mob
                val rally = leader.position().add(away.scale(10.0))
                if (threat != null && rally.distanceToSqr(threat.position()) <= mob.distanceToSqr(threat))
                    start.add(away.scale(10.0)) else rally
            }
            IncursionForce.RATLANTEANS -> {
                val slot = InvasionRuntime.memberId(mob)?.substringAfterLast(':')?.toIntOrNull() ?: mob.id
                start.add(away.yRot(scatter[Math.floorMod(slot - 1, scatter.size)]).scale(12.0))
            }
            IncursionForce.ENDERLINGS -> start.add(away.scale(9.0))
        }
        val step = minOf(range.toDouble() - 1.0, start.distanceTo(destination))
        val goal = BlockPos.containing(start.add(destination.subtract(start).normalize().scale(step)))
        if (!level.worldBorder.isWithinBounds(goal) || !budget.consume(now)) return
        val path = mob.navigation.createPath(goal, 0, range) ?: return
        if (blink && mob.onGround()) {
            // Only jump along a fresh native walking path; never snap to an unproven destination.
            for (i in minOf(path.nextNodeIndex + 7, path.nodeCount - 1) downTo path.nextNodeIndex) {
                val pos = path.getEntityPosAtNode(mob, i)
                if (start.distanceToSqr(pos) !in 16.0..64.0 || !level.isPositionEntityTicking(BlockPos.containing(pos))) continue
                if (threat != null && pos.distanceToSqr(threat.position()) <= mob.distanceToSqr(threat)) continue
                val box = mob.boundingBox.move(pos.subtract(start))
                if (!level.worldBorder.isWithinBounds(box) || !level.noCollision(mob, box) || level.containsAnyLiquid(box)) continue
                mob.navigation.stop()
                level.sendParticles(ParticleTypes.PORTAL, start.x, start.y + 1, start.z, 16, 0.3, 0.8, 0.3, 0.2)
                level.playSound(null, mob.blockPosition(), SoundEvents.ENDERMAN_TELEPORT, SoundSource.HOSTILE, 1f, 1f)
                mob.teleportTo(pos.x, pos.y, pos.z)
                return
            }
        }
        mob.navigation.moveTo(path, if (force == IncursionForce.RATLANTEANS) 2.0 else 1.0)
    }
}
