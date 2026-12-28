package com.goodcontent.pillagerscouts.system

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class CampaignTconLoadoutPolicyTest {
    @Test fun `pillager crossbow and vindicator cleaver produce different combat styles`() {
        val pillager = CampaignTconLoadoutPolicy.forEntity("minecraft:pillager")
        val vindicator = CampaignTconLoadoutPolicy.forEntity("minecraft:vindicator")

        assertEquals("tconstruct:crossbow", pillager?.weaponId)
        assertEquals(CampaignWeaponStyle.CROSSBOW, pillager?.style)
        assertEquals("tconstruct:cleaver", vindicator?.weaponId)
        assertEquals(CampaignWeaponStyle.CLEAVER, vindicator?.style)
        assertNotEquals(pillager?.style, vindicator?.style)
    }

    @Test fun `unneeded or malformed optional builds do not change native loadout`() {
        val errors = mutableListOf<Throwable>()
        assertNull(optionalCampaignWeapon<String>({ null }, errors::add))
        assertEquals(0, errors.size)
        assertNull(optionalCampaignWeapon<String>({ error("invalid material combination") }, errors::add))
        assertNull(optionalCampaignWeapon<String>({ throw NoSuchMethodError("optional API version") }, errors::add))
        assertEquals(2, errors.size)
        assertEquals("built weapon", optionalCampaignWeapon({ "built weapon" }, errors::add))
        assertEquals(2, errors.size)
    }

    @Test fun `even a zero native roll with Looting cannot produce the issued weapon`() {
        for (looting in listOf(0, 3, Int.MAX_VALUE)) {
            val minimumRoll = 0.0f - looting * 0.01f
            kotlin.test.assertFalse(minimumRoll < CampaignTconLoadoutPolicy.ISSUED_WEAPON_DROP_CHANCE)
        }
    }

    @Test fun `only configured campaign archetypes receive bounded-drop loadouts`() {
        for (entityId in listOf("minecraft:pillager", "minecraft:vindicator")) {
            assertEquals(0.0f, CampaignTconLoadoutPolicy.forEntity(entityId)?.equipmentDropChance)
            assertEquals(null, CampaignTconLoadoutPolicy.forCampaignMember(entityId, ""))
            assertEquals(
                CampaignTconLoadoutPolicy.forEntity(entityId),
                CampaignTconLoadoutPolicy.forCampaignMember(entityId, "campaign-1"),
            )
        }
        assertNull(CampaignTconLoadoutPolicy.forCampaignMember("minecraft:witch", "campaign-1"))
        assertNull(CampaignTconLoadoutPolicy.forCampaignMember("takesapillage:archer", "campaign-1"))
    }
}
