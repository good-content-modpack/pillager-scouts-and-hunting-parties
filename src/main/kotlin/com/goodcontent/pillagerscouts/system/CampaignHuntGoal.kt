package com.goodcontent.pillagerscouts.system

import net.minecraft.world.entity.Mob
import net.minecraft.world.entity.ai.goal.Goal
import net.minecraft.world.entity.monster.Pillager
import net.minecraft.world.entity.monster.RangedAttackMob
import net.minecraft.world.item.Items
import net.minecraft.world.entity.monster.SpellcasterIllager
import java.util.EnumSet

/** Briefly borrows MOVE only after native combat has failed to make progress. */
internal class CampaignHuntGoal(private val mob: Mob) : Goal() {
    private val progress = HuntProgress()
    private val navigation = CampaignHuntNavigation(mob)
    private val hasTconstruct = net.minecraftforge.fml.ModList.get().isLoaded("tconstruct")
    private var until = 0L
    private var cooldown = 0L
    private var ownedTarget: java.util.UUID? = null

    init { flags = EnumSet.of(Flag.MOVE) }

    private fun needsHunt(): Boolean {
        val target = mob.target ?: return false
        if (!CampaignTargetPolicy.eligible(mob, target) || InvasionRuntime.invasionId(mob) == null ||
            mob.distanceToSqr(target) > CampaignHuntNavigation.MAX_TARGET_DISTANCE_SQUARED) return false
        if (mob.isUsingItem || (mob is SpellcasterIllager && mob.isCastingSpell)) return false
        val visible = mob.sensing.hasLineOfSight(target)
        if (visible && recentlyAttacked(mob)) return false
        val reachSquared = when {
            mob is Pillager && mob.mainHandItem.`is`(Items.CROSSBOW) -> 64.0 // Native RangedCrossbowAttackGoal uses 8 blocks.
            mob is RangedAttackMob -> 256.0
            else -> (mob.bbWidth * 2.0) * (mob.bbWidth * 2.0) + target.bbWidth
        }
        return !visible || mob.distanceToSqr(target) > reachSquared
    }

    override fun canUse(): Boolean {
        if (!needsHunt() || (hasTconstruct && mob.goalSelector.availableGoals.any { it.isRunning && it.goal is CampaignTconCrossbowGoal })) {
            progress.reset()
            return false
        }
        val target = mob.target ?: return false
        val now = mob.level().gameTime
        val stalled = progress.stalled(now, target.uuid.toString(), mob.x, mob.y, mob.z, mob.navigation.isDone)
        return now >= cooldown && stalled
    }

    override fun start() {
        until = mob.level().gameTime + 100L
        ownedTarget = mob.target?.uuid
        mob.navigation.stop()
    }

    override fun canContinueToUse(): Boolean = mob.target?.uuid == ownedTarget && mob.level().gameTime < until && needsHunt()
    override fun requiresUpdateEveryTick(): Boolean = true
    override fun tick() {
        val target = mob.target
        if (target == null || target.uuid != ownedTarget || !CampaignTargetPolicy.eligible(mob, target)
            || mob.distanceToSqr(target) > CampaignHuntNavigation.MAX_TARGET_DISTANCE_SQUARED) {
            mob.navigation.stop()
            navigation.reset()
        } else navigation.tick(target)
    }
    override fun stop() {
        // Yield MOVE ownership without throwing away a useful route. Native combat
        // may replace/stop it immediately; an idle native goal must not cause a pause.
        if (mob.target?.uuid != ownedTarget || !needsHunt()) {
            mob.navigation.stop()
            navigation.reset()
        }
        ownedTarget = null
        progress.reset()
        cooldown = mob.level().gameTime + 40L
    }

    companion object {
        private data class Attack(val target: java.util.UUID, val tick: Long)
        private val attacks = java.util.WeakHashMap<Mob, Attack>()

        fun recordAttack(mob: Mob) {
            val target = mob.target ?: return
            if (InvasionRuntime.invasionId(mob) != null) attacks[mob] = Attack(target.uuid, mob.level().gameTime)
        }

        private fun recentlyAttacked(mob: Mob): Boolean {
            val attack = attacks[mob] ?: return false
            return attack.target == mob.target?.uuid && mob.level().gameTime - attack.tick in 0L..80L
        }
    }
}
