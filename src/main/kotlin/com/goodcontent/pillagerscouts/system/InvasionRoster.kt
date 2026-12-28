package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagerscouts.PillagerCampaignsConfig
import com.goodcontent.pillagerscouts.core.InvasionRules
import com.goodcontent.pillagerscouts.core.InvasionRuntimeSpec
import com.goodcontent.pillagerscouts.core.RecruitRole
import com.goodcontent.pillagerscouts.core.RecruitSpec
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import java.util.WeakHashMap
import net.minecraftforge.registries.ForgeRegistries

object InvasionRoster {
    private val authored = listOf(
        RecruitSpec("minecraft:pillager", 2, 0, RecruitRole.RANGED, weight = 4),
        RecruitSpec("takesapillage:archer", 2, 1, RecruitRole.RANGED, weight = 2, maximumPerSquad = 3, optional = true),
        RecruitSpec("takesapillage:skirmisher", 2, 0, RecruitRole.LINE, weight = 2, maximumPerSquad = 3, optional = true),
        RecruitSpec("minecraft:vindicator", 3, 1, RecruitRole.FRONTLINE, weight = 3, maximumPerSquad = 4),
        RecruitSpec("takesapillage:legioner", 3, 1, RecruitRole.FRONTLINE, weight = 2, maximumPerSquad = 3, optional = true),
        RecruitSpec("minecraft:witch", 4, 2, RecruitRole.SUPPORT, maximumPerSquad = 1),
        RecruitSpec("savage_and_ravage:griefer", 4, 2, RecruitRole.LINE, maximumPerSquad = 2, optional = true),
        RecruitSpec("savage_and_ravage:trickster", 4, 2, RecruitRole.SUPPORT, maximumPerSquad = 1, optional = true),
        RecruitSpec("savage_and_ravage:executioner", 5, 3, RecruitRole.ELITE, maximumPerSquad = 1, optional = true),
        RecruitSpec("savage_and_ravage:iceologer", 5, 3, RecruitRole.ELITE, maximumPerSquad = 1, optional = true),
        RecruitSpec("minecraft:evoker", 6, 4, RecruitRole.ELITE, maximumPerSquad = 1),
        RecruitSpec("minecraft:ravager", 8, 5, RecruitRole.ELITE, maximumPerSquad = 1),
    )

    private val serverSpecs = RosterSpecCache<MinecraftServer>()

    fun available(): List<RecruitSpec> = authored.filter { recruit ->
        ForgeRegistries.ENTITY_TYPES.containsKey(ResourceLocation(recruit.entityId))
    }

    fun runtimeSpec(): InvasionRuntimeSpec = InvasionRuntimeSpec.create(PillagerCampaignsConfig.rules(), available())

    fun runtimeSpec(server: MinecraftServer): InvasionRuntimeSpec =
        serverSpecs.get(server, PillagerCampaignsConfig.rules(), ::available)

    fun invalidate(server: MinecraftServer) = serverSpecs.invalidate(server)

    internal fun authored(): List<RecruitSpec> = authored
}

/** Entity types are fixed for a server's loaded registry; recheck on reload and changed rules. */
internal class RosterSpecCache<K : Any> {
    private val cache = WeakHashMap<K, InvasionRuntimeSpec>()
    fun get(key: K, rules: InvasionRules, recruits: () -> List<RecruitSpec>): InvasionRuntimeSpec {
        cache[key]?.takeIf { it.rules == rules }?.let { return it }
        return InvasionRuntimeSpec.create(rules, recruits()).also { cache[key] = it }
    }
    fun invalidate(key: K) { cache.remove(key) }
}
