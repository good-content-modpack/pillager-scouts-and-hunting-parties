package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagerscouts.PillagerCampaignsConfig
import com.goodcontent.pillagerscouts.core.InvasionRules
import com.goodcontent.pillagerscouts.core.InvasionRuntimeSpec
import com.goodcontent.pillagerscouts.core.IncursionUnit
import com.goodcontent.pillagerscouts.core.RecruitSpec
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import java.util.WeakHashMap
import net.minecraftforge.registries.ForgeRegistries

object InvasionRoster {
    private val authored = IncursionUnit.entries.map { it.recruit() }

    private val serverSpecs = RosterSpecCache<MinecraftServer>()

    fun available(): List<RecruitSpec> = authored.filter { recruit ->
        ForgeRegistries.ENTITY_TYPES.containsKey(ResourceLocation(recruit.entityId)) &&
            (recruit.entityId != IncursionUnit.ENDERMAN.id ||
                ForgeRegistries.ENTITY_TYPES.containsKey(ResourceLocation(IncursionUnit.BLASTLING.id)))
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
