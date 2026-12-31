package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagerscouts.PillagerCampaignsMod
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Mob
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
                .getMethod("recordApproach", ServerLevel::class.java, List::class.java, List::class.java, String::class.java)
        }) { failure -> PillagerCampaignsMod.LOGGER.warn("Player Traces has no compatible campaign approach receiver", failure) }
    }

    private val memberReceiver by lazy {
        if (!ModList.get().isLoaded("footprints_and_death_echoes")) null else resolveStaticTraceReceiver({
            Class.forName("com.goodcontent.footprintsanddeathechoes.server.CampaignTraces")
                .getMethod("observeMember", Mob::class.java)
        }) { failure -> PillagerCampaignsMod.LOGGER.warn("No compatible campaign footprint receiver", failure) }
    }
    private var reported = false
    fun observeMember(mob: Mob) {
        try {
            memberReceiver?.invoke(null, mob)
        } catch (e: Exception) {
            if (!reported) PillagerCampaignsMod.LOGGER.warn("Could not record campaign footprints", e)
            reported = true
        } catch (e: LinkageError) {
            if (!reported) PillagerCampaignsMod.LOGGER.warn("Incompatible campaign footprint receiver", e)
            reported = true
        }
    }

    fun record(level: ServerLevel, id: String, anchor: BlockPos, force: String) {
        try {
            val method = receiver ?: return
            val route = VirtualCampaignRouting.approachTo(id, anchor)
            if (route.isNotEmpty()) method.invoke(null, level, route, VirtualCampaignRouting.supports(id, route), force)
        } catch (e: Exception) {
            PillagerCampaignsMod.LOGGER.warn("Could not record campaign approach {}", id, e)
        } catch (e: LinkageError) {
            PillagerCampaignsMod.LOGGER.warn("Incompatible campaign trace receiver", e)
        }
    }
}
