package com.goodcontent.pillagerscouts.system

import com.goodcontent.deathsdoor.api.InjuryApi
import net.minecraft.world.entity.player.Player
import net.minecraftforge.fml.ModList

internal object InjuryCompat {
    fun semanticHealth(player: Player): Float =
        if (ModList.get().isLoaded("deaths_door")) InjuryApi.semanticHealth(player) else player.health
}
