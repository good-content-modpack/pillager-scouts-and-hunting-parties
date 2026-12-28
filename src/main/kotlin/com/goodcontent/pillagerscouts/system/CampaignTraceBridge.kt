package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagerscouts.PillagerCampaignsMod
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.fml.ModList
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Optional consumer. A missing/older Traces install must never turn committed spawns into retries. */
internal fun resolveStaticTraceReceiver(lookup: () -> Method, report: (Throwable) -> Unit): Method? = try {
    val method = lookup()
    if (Modifier.isStatic(method.modifiers)) method else {
        report(NoSuchMethodException("Campaign trace receiver must be static"))
        null
    }
} catch (failure: ReflectiveOperationException) {
    report(failure)
    null
} catch (failure: LinkageError) {
    report(failure)
    null
}

internal object CampaignTraceBridge {
    private val receiver by lazy {
        if (!ModList.get().isLoaded("footprints_and_death_echoes")) null else resolveStaticTraceReceiver({
            Class.forName("com.goodcontent.footprintsanddeathechoes.server.CampaignTraces")
                .getMethod("recordApproach", List::class.java, List::class.java)
        }) { failure -> PillagerCampaignsMod.LOGGER.warn("Player Traces has no compatible campaign approach receiver", failure) }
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
