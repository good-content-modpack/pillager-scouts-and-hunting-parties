package com.goodcontent.pillagerscouts.gametest

import com.goodcontent.pillagerscouts.PillagerCampaignsMod
import com.goodcontent.pillagerscouts.core.*
import com.goodcontent.pillagerscouts.data.PillagerWorldData
import com.goodcontent.pillagerscouts.system.*
import com.mojang.authlib.GameProfile
import io.netty.channel.embedded.EmbeddedChannel
import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.network.Connection
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.resources.ResourceLocation
import net.minecraftforge.registries.ForgeRegistries
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.Mob
import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.world.entity.projectile.ThrownPotion
import net.minecraft.world.item.Items
import net.minecraft.world.level.GameType
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.phys.AABB
import net.minecraftforge.gametest.GameTestHolder
import net.minecraftforge.gametest.PrefixGameTestTemplate
import slimeknights.tconstruct.library.tools.item.ranged.ModifiableCrossbowItem
import java.util.UUID

/** Keep the world, provider AI, insertion, player connections and damage hooks real.
 * Only the journey, packet clock and intervals between waves are accelerated. */
@GameTestHolder(PillagerCampaignsMod.MOD_ID)
@PrefixGameTestTemplate(false)
object IncursionGameTests {
    private class Arena(val helper: GameTestHelper) {
        val level = helper.level
        val data = PillagerWorldData.get(level.server)
        val spec = InvasionRoster.runtimeSpec()
        val base = helper.absolutePos(BlockPos(15, 2, 16))
        val anchor = BlockPoint("minecraft:overworld", base.x, base.y, base.z)
        val target = anchor.copy(x = base.x + 8)
        private val channels = mutableListOf<EmbeddedChannel>()
        private val original = data.snapshot()
        private val commits = CampaignCommitBudget()
        private var packetClock = 0L
        private fun join(name: String): ServerPlayer {
            val player = ServerPlayer(level.server, level, GameProfile(UUID.randomUUID(), name))
            val connection = Connection(PacketFlow.SERVERBOUND)
            channels += EmbeddedChannel(connection)
            level.server.playerList.placeNewPlayer(connection, player)
            player.setGameMode(GameType.SURVIVAL)
            return player
        }
        val defender = join("Def${base.x}")
        val partner = join("Partner${base.x}")
        val players = listOf(defender, partner)
        var id = ""
        var members = emptyList<Mob>()
        init {
            for (x in -14..16) for (z in -14..14) {
                level.setBlockAndUpdate(base.offset(x, -1, z), Blocks.STONE.defaultBlockState())
                for (y in 0..3) level.setBlockAndUpdate(base.offset(x, y, z), Blocks.AIR.defaultBlockState())
            }
            PillagerCampaignsGameTests.establishPresence(defender, target)
        }

        fun deploy(force: IncursionForce, kind: EncounterKind, tier: Int, wave: Int) {
            id = "arena:$force:$kind:$tier:$wave"
            players.forEachIndexed { index, player ->
                player.moveTo(target.x + .5, target.y.toDouble(), target.z + .5 + index * 2)
                player.health = player.maxHealth
                player.removeAllEffects()
            }
            val size = EncounterPolicy.memberCount(kind, tier, 1, spec.rules)
            val waves = (0..if (kind == EncounterKind.SCOUT) 0 else 2).map {
                RegionalRoster.plan(spec, force, kind, tier, it, size)
            }
            val invasion = InvasionState(id, kind, defender.stringUUID, players.map { it.stringUUID }, tier,
                waves, currentWave = wave, phase = InvasionPhase.ACTIVE, routeTarget = target, anchor = anchor)
            for (prior in waves.take(wave)) {
                prior.materializedMembers = prior.members.size
                prior.queuedMembers = prior.members.size
                invasion.defeatedMemberIds.addAll(prior.members.map { it.memberId })
            }
            val plan = waves[wave]
            for (packet in plan.members.chunked(6)) {
                packetClock += 20
                val effect = DirectorEffect("packet:$packetClock", EffectKind.MATERIALIZE, defender.stringUUID,
                    id, kind, wave, anchor, packet, invasion.participantPlayerIds)
                helper.assertTrue(PillagerCampaignsGameTests.materializeFixture(helper, defender, effect, commits,
                    packetClock, invasion), "$id failed insertion of $packet")
                plan.materializedMembers += packet.size
                plan.queuedMembers += packet.size
                invasion.materializedEntityIds.putAll(data.invasionSnapshot(id)!!.materializedEntityIds)
            }
            val snapshot = data.snapshot()
            snapshot.tracks.getValue(defender.stringUUID).invasion = invasion
            data.restoreSnapshot(snapshot, spec)
            members = InvasionRuntime.liveMembers(level.server, id)
            helper.assertTrue(members.size == plan.members.size, "$id incomplete wave")
            for (mob in members) {
                val unit = plan.members.single { it.memberId == InvasionRuntime.memberId(mob) }
                helper.assertTrue(IncursionCombat.id(mob) == unit.recruitId && mob.target === defender &&
                    mob.persistentData.getString(IncursionCombat.FORCE) == force.name, "$id wrong recruit or provenance: $mob")
                if (mob is net.minecraft.world.entity.raid.Raider) {
                    helper.assertTrue(mob.goalSelector.availableGoals.none { it.goal.javaClass.simpleName == "HoldGroundAttackGoal" },
                        "$id retained a native target broadcaster: $mob")
                }
                if (unit.recruitId == IncursionUnit.PILLAGER.id) {
                    val basic = tier == 0 || unit.basicCrossbow
                    helper.assertTrue(if (basic) mob.mainHandItem.`is`(Items.CROSSBOW)
                        else mob.mainHandItem.item is ModifiableCrossbowItem, "$id incorrect crossbow: $unit")
                }
            }
        }

        fun clear() {
            InvasionRuntime.retire(level.server, id)
            level.getEntitiesOfClass(Projectile::class.java, AABB(base).inflate(32.0)).forEach { it.discard() }
            data.transition(DirectorFrame(0, commands = listOf(DirectorCommand.Reset(defender.stringUUID))), spec)
        }
        fun finish() {
            players.forEach { level.server.playerList.remove(it) }
            channels.forEach { it.finishAndReleaseAll() }
            data.restoreSnapshot(original, spec)
            helper.succeed()
        }
    }

    @JvmStatic
    @GameTest(templateNamespace = PillagerCampaignsMod.MOD_ID, template = "wide_arena", batch = "regional_defenses", timeoutTicks = 120)
    fun nativeBodiesRespectDoorWidthAndHeight(helper: GameTestHelper) {
        val level = helper.level
        val base = helper.absolutePos(BlockPos(16, 2, 16))
        // Enclose the starting position so no partial path or detour around a wall can pass.
        for (x in -9..9) for (z in -9..9) {
            level.setBlockAndUpdate(base.offset(x, -1, z), Blocks.STONE.defaultBlockState())
            val wall = maxOf(kotlin.math.abs(x), kotlin.math.abs(z)) == 4
            for (y in 0..3) level.setBlockAndUpdate(base.offset(x, y, z),
                (if (wall) Blocks.STONE else Blocks.AIR).defaultBlockState())
        }
        val testUnits = listOf(IncursionUnit.PILLAGER, IncursionUnit.RATBOT, IncursionUnit.FERAL,
            IncursionUnit.WATCHLING, IncursionUnit.BLASTLING, IncursionUnit.SNARELING, IncursionUnit.ENDERMAN)
        for ((width, height) in listOf(1 to 2, 1 to 3, 2 to 3)) {
            for (z in 0 until width) for (y in 0 until height)
                level.setBlockAndUpdate(base.offset(4, y, z), Blocks.AIR.defaultBlockState())
            for (unit in testUnits) {
                val type = ForgeRegistries.ENTITY_TYPES.getValue(ResourceLocation(unit.id))!!
                val mob = type.create(level) as Mob
                mob.moveTo(base.x + .5, base.y.toDouble(), base.z + .5)
                mob.setOnGround(true)
                val fits = mob.bbWidth <= width && mob.bbHeight <= height
                val route = mob.navigation.createPath(base.offset(7, 0, 0), 0, 12)
                helper.assertTrue((route?.canReach() == true) == fits,
                    "${unit.id} ${mob.bbWidth}x${mob.bbHeight} at ${width}x$height doorway: $route")
            }
        }
        helper.succeed()
    }

    @JvmStatic
    @GameTest(templateNamespace = PillagerCampaignsMod.MOD_ID, template = "wide_arena", batch = "regional_canopy", timeoutTicks = 120)
    fun enderlingPacketSkipsLowCanopyBeforeCommitting(helper: GameTestHelper) {
        val level = helper.level
        val base = helper.absolutePos(BlockPos(8, 2, 16))
        for (x in -6..21) for (z in -6..6) {
            level.setBlockAndUpdate(base.offset(x, -1, z), Blocks.STONE.defaultBlockState())
            for (y in 0..3) level.setBlockAndUpdate(base.offset(x, y, z),
                (if (x <= 5 && y == 2) Blocks.STONE else Blocks.AIR).defaultBlockState())
        }
        val origin = BlockPoint("minecraft:overworld", base.x, base.y, base.z)
        val target = origin.copy(x = base.x + 16)
        val request = VirtualCampaignRouting.Request("canopy", "canopy:assault", origin, target, "canopy")
        val plan = RegionalRoster.plan(InvasionRoster.runtimeSpec(), IncursionForce.ENDERLINGS, EncounterKind.ASSAULT, 0, 0, 16)
        val types = requireNotNull(InvasionRuntime.packetTypes(plan.members.take(6), true))
        helper.assertTrue(LoadedSpawnChecks.packetPositions(level, base, List(6) { EntityType.PILLAGER }).size == 6,
            "The first site must admit an ordinary Pillager packet")
        helper.assertTrue(LoadedSpawnChecks.packetPositions(level, base, types).isEmpty(),
            "Two air blocks must not admit tall Enderlings")
        try {
            VirtualCampaignRouting.enqueue(level, request, target, VirtualCampaignRouting.Band(8, 16), emptyList(), types)
            repeat(32) { VirtualCampaignRouting.tick() }
            val anchor = VirtualCampaignRouting.poll(request)?.route?.singleOrNull() ?: error("No full packet site past canopy")
            val pos = BlockPos(anchor.x, anchor.y, anchor.z)
            helper.assertTrue(anchor.x > origin.x && LoadedSpawnChecks.packetPositions(level, pos, types).size == 6,
                "A fixed deployment must fit the selected packet on its witness, not just the default body")
        } finally {
            VirtualCampaignRouting.discard(request.id)
        }
        helper.succeed()
    }

    @JvmStatic
    @GameTest(templateNamespace = PillagerCampaignsMod.MOD_ID, template = "wide_arena", batch = "regional_hunts", timeoutTicks = 240)
    fun eachHuntSwitchesToTraderAndBreaksContact(helper: GameTestHelper) {
        val a = Arena(helper)
        val trader = EntityType.WANDERING_TRADER.create(a.level)!!
        trader.isNoAi = true
        trader.moveTo(a.base.x + 6.5, a.base.y.toDouble(), a.base.z - 2.5)
        helper.assertTrue(a.level.addFreshEntity(trader), "Trader must enter the arena")
        var index = 0
        var tick = 0
        var starts = emptyMap<UUID, net.minecraft.world.phys.Vec3>()
        var waiting = false
        helper.onEachTick {
            val force = IncursionForce.entries[index]
            if (tick == 0 && !waiting) {
                a.deploy(force, EncounterKind.SCOUT, 0, 0)
                val party = a.data.hunt(a.id)!!
                val hit = a.members.first()
                helper.assertTrue(hit.hurt(a.level.damageSources().playerAttack(a.defender), 1f) && party.resisted,
                    "$force did not register resistance")
                waiting = true
                return@onEachTick
            } else if (waiting) {
                val party = a.data.hunt(a.id)!!
                if (a.members.none { it.target === trader } || a.members.any { !it.onGround() }) {
                    tick++
                    helper.assertTrue(tick <= 24, "$force no trader switch: $party trader=${trader.isAlive}/${trader.isInvisible} " +
                        "player=${a.level.getPlayerByUUID(a.defender.uuid)} live=${a.members.map { listOf(it.tickCount, it.target, it.onGround(), it.sensing.hasLineOfSight(trader), it.canAttack(trader), it.persistentData.getString(InvasionRuntime.KIND_TAG)) }}")
                    return@onEachTick
                }
                helper.assertTrue(party.trader == trader.stringUUID, "$force must acquire one shared victim: $party vs ${trader.stringUUID}")
                waiting = false
                tick = 0
                val outcome = a.data.transition(DirectorFrame(HuntingParty.BREAK_OFF,
                    listOf(PlayerObservation(a.defender.stringUUID, true, true, true, a.target))), a.spec)
                helper.assertTrue(outcome.events.any { it.type == "withdrawal" }, "$force did not withdraw")
                starts = a.members.associate { it.uuid to it.position() }
                helper.assertTrue(!trader.hurt(a.level.damageSources().mobAttack(a.members.first()), 2f), "$force hit after break-off")
            } else {
                val party = a.data.hunt(a.id)!!
                if (tick == 1) {
                    helper.assertTrue(party.nextPotion == 0L, "Stationary defenders must not be slowed")
                    a.partner.moveTo(a.partner.x - 0.6, a.partner.y, a.partner.z)
                    // Simulate a patrol shouting after this party has already been disarmed.
                    a.members.filterIsInstance<net.minecraft.world.entity.raid.Raider>().forEach { it.isAggressive = true }
                }
                if (tick >= 2) for (mob in a.members) {
                    mob.target = a.partner
                    helper.assertTrue(IncursionCombat.escaping(mob) && mob.target == null && !mob.isAggressive,
                        "$force resumed combat during retreat: ${IncursionCombat.id(mob)} tick=$tick age=${mob.tickCount} " +
                            "target=${mob.target} aggressive=${mob.isAggressive} fleeing=${IncursionCombat.escaping(mob)} " +
                            "alive=${mob.isAlive} party=$party")
                }
                if (tick == 3) {
                    val potions = a.level.getEntitiesOfClass(ThrownPotion::class.java, AABB(a.base).inflate(20.0))
                    helper.assertTrue(potions.size == if (force == IncursionForce.PILLAGERS) 1 else 0,
                        "$force escape potion count ${potions.size}")
                    if (force == IncursionForce.ENDERLINGS) helper.assertTrue(a.members.any {
                        it.position().distanceTo(starts.getValue(it.uuid)) >= 4.0
                    }, "No Enderling blinked on a clear escape path")
                }
                if (tick == 14) {
                    helper.assertTrue(a.members.all { it.isAlive && it.x < starts.getValue(it.uuid).x },
                        "$force did not escape away from defender: ${a.members.map { it.position() }} from $starts")
                    if (force == IncursionForce.RATLANTEANS) {
                        val offsets = a.members.map { it.z - starts.getValue(it.uuid).z }
                        helper.assertTrue(offsets.min() < -0.5 && offsets.max() > 0.5, "Ratbots failed to scatter: $offsets")
                    }
                    PillagerCampaignsMod.LOGGER.info("Regional hunt {}: {} members escaped, shared cooldown {}", force, a.members.size, party.nextPotion)
                    a.clear()
                    if (++index == IncursionForce.entries.size) { trader.discard(); a.finish(); return@onEachTick }
                    tick = -1
                }
            }
            tick++
        }
    }

    @JvmStatic
    @GameTest(templateNamespace = PillagerCampaignsMod.MOD_ID, template = "wide_arena", batch = "regional_assaults", timeoutTicks = 4000)
    fun regionalAssaultWavesUseTheirProvidersAndAttack(helper: GameTestHelper) {
        val a = Arena(helper)
        val cases = IncursionForce.entries.flatMap { force -> listOf(0, 5).flatMap { tier ->
            (0..2).map { Triple(force, tier, it) }
        } }
        var index = 0
        var tick = 0
        var damaged = false
        helper.onEachTick {
            val (force, tier, wave) = cases[index]
            if (tick == 0) {
                a.deploy(force, EncounterKind.ASSAULT, tier, wave)
                val first = a.members.first()
                val other = a.members.last()
                helper.assertTrue(!first.hurt(a.level.damageSources().mobAttack(other), 2f), "${a.id} friendly damage")
                if (wave == 0) {
                    a.members.forEach(InvasionRuntime::maintainTarget)
                    helper.assertTrue(a.players.all { p -> a.members.any { it.target === p } }, "${a.id} no spread of fire")
                }
            } else {
                for (player in a.players) {
                    if (player.health < player.maxHealth && InvasionRuntime.invasionId(player.lastHurtByMob) == a.id) damaged = true
                    player.health = player.maxHealth
                }
                if (tick == 180 || (tick >= 60 && damaged)) {
                    helper.assertTrue(damaged, "${a.id} no damage: players=${a.players.map { listOf(it.position(), it.tickCount, it.health, it.lastHurtByMob) }} " +
                        "attackers=${a.members.take(4).map { listOf(it.position(), it.tickCount, it.target, it.isRemoved, it.sensing.hasLineOfSight(a.defender)) }}")
                    PillagerCampaignsMod.LOGGER.info("Regional assault {}: {} deployed, provider combat confirmed", a.id, a.members.size)
                    a.clear()
                    if (++index == cases.size) { a.finish(); return@onEachTick }
                    tick = -1
                    damaged = false
                }
            }
            tick++
        }
    }
}
