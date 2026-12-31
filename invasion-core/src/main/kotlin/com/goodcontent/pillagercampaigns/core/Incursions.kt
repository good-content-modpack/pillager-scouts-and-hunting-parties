package com.goodcontent.pillagerscouts.core

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/** A region is a property of the destination, never a population or a claim on chunks. */
@Serializable
enum class IncursionForce(val label: String, val singular: String) {
    PILLAGERS("Pillagers", "Pillager"), RATLANTEANS("Ratlanteans", "Ratlantean"), ENDERLINGS("Enderlings", "Enderling");

    companion object {
        fun at(seed: Long, x: Int, z: Int): IncursionForce {
            val cx = Math.floorDiv(x, 32) + 0.5
            val cz = Math.floorDiv(z, 32) + 0.5
            return entries.maxBy { force ->
                val salt = seed + (force.ordinal + 1) * -7046029254386353131L
                8 * field(salt, cx / 32, cz / 32) + 3 * field(salt + 1, cx / 16, cz / 16) +
                    field(salt + 2, cx / 8, cz / 8)
            }
        }

        private fun field(seed: Long, x: Double, z: Double): Double {
            fun sample(i: Long, j: Long): Double {
                var n = seed xor (i * 341873128712L) xor (j * 132897987541L)
                n = (n xor (n ushr 30)) * -4658895280553007687L
                n = (n xor (n ushr 27)) * -7723592293110705685L
                return (n xor (n ushr 31)).toDouble() / Long.MAX_VALUE
            }
            fun smooth(t: Double) = t * t * (3 - 2 * t)
            val i = floor(x).toLong()
            val j = floor(z).toLong()
            val u = smooth(x - i)
            val v = smooth(z - j)
            fun row(k: Long) = (1 - u) * sample(i, k) + u * sample(i + 1, k)
            return (1 - v) * row(j) + v * row(j + 1)
        }
    }
}

/** Baseline unarmoured, single-attacker DPS; no estimates for accuracy, CC or Tinkers material rolls. */
enum class IncursionUnit(val force: IncursionForce, val id: String, val hp: Int, val dps: Double, val role: RecruitRole) {
    PILLAGER(IncursionForce.PILLAGERS, "minecraft:pillager", 24, 80.0 / 56.5, RecruitRole.RANGED),
    SKIRMISHER(IncursionForce.PILLAGERS, "takesapillage:skirmisher", 24, 4.8, RecruitRole.LINE),
    VINDICATOR(IncursionForce.PILLAGERS, "minecraft:vindicator", 24, 13.0, RecruitRole.FRONTLINE),
    RATBOT(IncursionForce.RATLANTEANS, "rats:ratlantean_ratbot", 40, 80.0 / 24, RecruitRole.RANGED),
    FERAL(IncursionForce.RATLANTEANS, "rats:feral_ratlantean", 80, 10.0, RecruitRole.ELITE),
    BLASTLING(IncursionForce.ENDERLINGS, "goety:blastling", 32, 2.0, RecruitRole.RANGED),
    WATCHLING(IncursionForce.ENDERLINGS, "goety:watchling", 24, 3.58, RecruitRole.LINE),
    SNARELING(IncursionForce.ENDERLINGS, "goety:snareling", 20, 2.0, RecruitRole.SUPPORT),
    ENDERMAN(IncursionForce.ENDERLINGS, "minecraft:enderman", 40, 7.0, RecruitRole.ELITE);

    val specialist get() = role != RecruitRole.RANGED && role != RecruitRole.LINE
    fun recruit() = RecruitSpec(id, if (specialist) 3 else 2, if (specialist) 1 else 0, role,
        maximumPerSquad = if (specialist) 1 else 48, optional = !id.startsWith("minecraft:"))
}

object RegionalRoster {
    private val units = IncursionUnit.entries.associateBy { it.id }
    fun forceOf(id: String) = units[id]?.force ?: IncursionForce.PILLAGERS

    /** Standalone fixtures and custom simulator rosters need not have either optional provider. */
    fun select(spec: InvasionRuntimeSpec, seed: Long, target: BlockPoint): IncursionForce? {
        val present = spec.recruits.mapNotNull { units[it.entityId] }.toSet()
        if (IncursionUnit.PILLAGER !in present || (IncursionUnit.RATBOT !in present && IncursionUnit.BLASTLING !in present)) return null
        val region = IncursionForce.at(seed, target.x, target.z)
        return if (present.any { it.force == region && it.role == RecruitRole.RANGED }) region else IncursionForce.PILLAGERS
    }

    // Standard TConstruct arrow: projectile damage 2 × launch speed 3. Material
    // traits and conditional modifiers are not guaranteed damage. Budget the actual
    // launcher cadence and mix launchers with ordinary crossbows, not a damage nerf.
    const val TCON_INTERVAL = 40
    private const val TCON_DPS = 6.0 * 20 / TCON_INTERVAL
    fun paperDps(member: MemberPlan, intensity: Int): Double {
        val unit = units.getValue(member.recruitId)
        return if (unit == IncursionUnit.PILLAGER && intensity > 0 && !member.basicCrossbow) TCON_DPS else unit.dps
    }

    data class Budget(val hp: Int, val dps: Double)
    fun budget(kind: EncounterKind, size: Int, wave: Int, intensity: Int): Budget {
        // 3–6 solo hunters in Ratbot units. Seven Ratbots are the largest common budget
        // that still fits the twelve-member Pillager cap. Assaults use Pillager units.
        val hp = if (kind == EncounterKind.SCOUT) 40 * size.coerceAtMost(7) else size * 24
        val finalWave = kind == EncounterKind.ASSAULT && wave == 2 && intensity > 0
        return Budget(hp, hp / 12.0 + if (finalWave) 10.0 / 3 else 0.0)
    }

    fun plan(spec: InvasionRuntimeSpec, force: IncursionForce, kind: EncounterKind, intensity: Int,
             wave: Int, size: Int): WavePlan {
        val pool = spec.recruits.filter { it.unlockIntensity <= intensity }.mapNotNull { units[it.entityId] }
            .filter { it.force == force }
        val ranged = pool.single { it.role == RecruitRole.RANGED }
        val line = pool.singleOrNull { it.role == RecruitRole.LINE }
        val shock = if (kind == EncounterKind.SCOUT || wave == 0 || spec.rules.assaultGroupCap < 2) null else pool.singleOrNull {
            it.specialist && (it.role == RecruitRole.SUPPORT) == (wave == 1)
        }
        val target = budget(kind, size, wave, intensity)
        val cap = if (kind == EncounterKind.SCOUT) spec.rules.scoutGroupCap else spec.rules.assaultGroupCap
        // With a fixed specialist, the closest HP fit for each line count is near the rounded ranged count.
        var best = Double.POSITIVE_INFINITY
        var chosen = emptyList<IncursionUnit>()
        var upgraded = 0
        val ordinarySlots = cap - if (shock != null) 1 else 0
        val maxLine = if (line == null) 0 else minOf(ordinarySlots - 1, target.hp / line.hp + 1)
        for (melee in 0..maxLine) {
            val hp = melee * (line?.hp ?: 0) + (shock?.hp ?: 0)
            val damage = melee * (line?.dps ?: 0.0) + (shock?.dps ?: 0.0)
            val center = ((target.hp - hp).toDouble() / ranged.hp).roundToInt()
            val room = ordinarySlots - melee
            for (shooters in (center - 1).coerceIn(1, room)..(center + 1).coerceIn(1, room)) {
                val h = abs(hp + shooters * ranged.hp - target.hp).toDouble() / target.hp
                val remaining = target.dps - damage - shooters * ranged.dps
                val premium = TCON_DPS - IncursionUnit.PILLAGER.dps
                val launchers = if (ranged == IncursionUnit.PILLAGER && intensity > 0)
                    (remaining / premium).roundToInt().coerceIn(0, shooters) else 0
                val d = abs(remaining - launchers * premium) / target.dps
                // Prefer a mixed line when it fits; a Vindicator already fills the melee role.
                val screen = if (line != null && shock == null && melee == 0 && intensity > 0) 0.1 else 0.0
                val score = (if (maxOf(h, d) > 0.100001) 10.0 else 0.0) + 2 * h + d + screen
                if (score < best) {
                    best = score
                    upgraded = launchers
                    chosen = buildList {
                        shock?.let(::add)
                        repeat(melee) { add(requireNotNull(line)) }
                        repeat(shooters) { add(ranged) }
                    }
                }
            }
        }
        check(chosen.isNotEmpty())
        // Delivery is packetised. Establish a firing line before sending the melee
        // screen; the final wave instead commits its shock troop in the first packet.
        val ordered = if (kind == EncounterKind.ASSAULT && wave == 0)
            chosen.sortedBy { it.role != RecruitRole.RANGED } else chosen
        var issued = 0
        val members = ordered.mapIndexed { i, unit ->
            val shooter = unit == IncursionUnit.PILLAGER && intensity > 0
            val basic = shooter && issued >= upgraded
            if (shooter && !basic) issued++
            MemberPlan("wave:$wave:member:${i + 1}", unit.id, unit.recruit().cost, wave, basicCrossbow = basic)
        }
        return WavePlan(wave, members.sumOf { it.cost }, members)
    }
}
