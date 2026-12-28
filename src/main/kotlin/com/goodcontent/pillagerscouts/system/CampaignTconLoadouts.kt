package com.goodcontent.pillagerscouts.system

import net.minecraft.resources.ResourceLocation
import net.minecraft.util.RandomSource
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.Mob
import net.minecraft.world.item.ItemStack
import net.minecraftforge.registries.ForgeRegistries
import slimeknights.tconstruct.library.tools.helper.ToolBuildHandler
import slimeknights.tconstruct.library.tools.item.IModifiable

internal enum class CampaignWeaponStyle {
    CROSSBOW,
    CLEAVER,
}

internal data class CampaignTconLoadout(
    val entityId: String,
    val weaponId: String,
    val style: CampaignWeaponStyle,
    val equipmentDropChance: Float = 0.0f,
)

internal object CampaignTconLoadoutPolicy {
    // Mob subtracts a Looting multiplier from its random roll. Zero is not a
    // no-drop flag; this finite value is below every result for an Int Looting level.
    const val ISSUED_WEAPON_DROP_CHANCE = -Float.MAX_VALUE
    private val loadouts = listOf(
        CampaignTconLoadout("minecraft:pillager", "tconstruct:crossbow", CampaignWeaponStyle.CROSSBOW),
        CampaignTconLoadout("minecraft:vindicator", "tconstruct:cleaver", CampaignWeaponStyle.CLEAVER),
    ).associateBy(CampaignTconLoadout::entityId)

    fun forEntity(entityId: String): CampaignTconLoadout? = loadouts[entityId]

    fun forCampaignMember(entityId: String, invasionId: String): CampaignTconLoadout? =
        if (invasionId.isBlank()) null else forEntity(entityId)
}

/** Builds authentic, material-valid TConstruct weapons only for campaign-owned vanilla recruits. */
internal object CampaignTconLoadouts {
    /** The authored TConstruct fixture deliberately fails if its required provider cannot build the weapon. */
    fun apply(mob: Mob) {
        build(mob)?.let { (loadout, weapon) -> equip(mob, loadout, weapon) }
    }

    fun build(mob: Mob): Pair<CampaignTconLoadout, ItemStack>? {
        val entityId = ForgeRegistries.ENTITY_TYPES.getKey(mob.type)?.toString() ?: return null
        val loadout = CampaignTconLoadoutPolicy.forCampaignMember(
            entityId,
            mob.persistentData.getString(InvasionRuntime.INVASION_TAG),
        ) ?: return null
        val weaponItem = ForgeRegistries.ITEMS.getValue(ResourceLocation(loadout.weaponId)) as? IModifiable
            ?: error("Pinned TConstruct weapon ${loadout.weaponId} is unavailable")
        val seed = mob.uuid.mostSignificantBits xor mob.uuid.leastSignificantBits
        val weapon = ToolBuildHandler.buildItemRandomMaterials(weaponItem, RandomSource.create(seed))
        check(!weapon.isEmpty) { "TConstruct failed to build ${loadout.weaponId} from valid materials" }
        return loadout to weapon
    }

    fun equip(mob: Mob, loadout: CampaignTconLoadout, weapon: ItemStack) {
        mob.setItemSlot(EquipmentSlot.MAINHAND, weapon)
        mob.setCanPickUpLoot(false)
        EquipmentSlot.values().forEach { slot -> mob.setDropChance(slot,
            if (slot == EquipmentSlot.MAINHAND) CampaignTconLoadoutPolicy.ISSUED_WEAPON_DROP_CHANCE else loadout.equipmentDropChance) }
    }
}

internal inline fun <T> optionalCampaignWeapon(build: () -> T?, report: (Throwable) -> Unit): T? = try {
    build()
} catch (failure: RuntimeException) {
    report(failure)
    null
} catch (failure: LinkageError) {
    report(failure)
    null
}
