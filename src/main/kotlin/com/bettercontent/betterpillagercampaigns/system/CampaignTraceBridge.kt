package com.bettercontent.betterpillagercampaigns.system

import com.bettercontent.betterpillagercampaigns.PillagerCampaignsMod
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.fml.ModList

/** Optional consumer. A missing/older Traces install must never turn committed spawns into retries. */
internal object CampaignTraceBridge {
    private val receiver by lazy {
        if (!ModList.get().isLoaded("better_player_traces")) null else try {
            Class.forName("com.bettercontent.betterplayertraces.server.CampaignTraces")
                .getMethod("recordApproach", List::class.java, List::class.java)
        } catch (e: ReflectiveOperationException) {
            PillagerCampaignsMod.LOGGER.warn("Player Traces has no campaign approach receiver", e)
            null
        }
    }

    fun record(id: String, anchor: BlockPos, viewers: () -> List<ServerPlayer>) {
        try {
            val method = receiver ?: return
            val route = VirtualCampaignRouting.approachTo(id, anchor)
            if (route.isNotEmpty()) method.invoke(null, viewers(), route)
        } catch (e: Exception) {
            PillagerCampaignsMod.LOGGER.warn("Could not record campaign approach {}", id, e)
        } catch (e: LinkageError) {
            PillagerCampaignsMod.LOGGER.warn("Incompatible campaign trace receiver", e)
        }
    }
}
