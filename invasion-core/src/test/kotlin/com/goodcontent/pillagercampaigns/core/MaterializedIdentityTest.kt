package com.goodcontent.pillagerscouts.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.*

class MaterializedIdentityTest {
    private val first = "00000000-0000-0000-0000-000000000001"
    private val second = "00000000-0000-0000-0000-000000000002"
    private val third = "00000000-0000-0000-0000-000000000003"
    private fun invasion() = InvasionState("saved", EncounterKind.ASSAULT, "player", listOf("player"), 0,
        listOf(WavePlan(0, 6, listOf(MemberPlan("a", "minecraft:pillager", 2), MemberPlan("b", "minecraft:pillager", 2),
            MemberPlan("c", "minecraft:pillager", 2)))))

    @Test fun `saved member needs no replacement while unloaded and only its UUID may rejoin`() {
        val invasion = invasion()
        assertTrue(invasion.rememberMaterializedEntities(mapOf("a" to first)))
        val json = Json.encodeToString(invasion)
        val restored = Json.decodeFromString<InvasionState>(json)
        invasion.materializedEntityIds.clear()
        assertTrue(restored.validMaterializedEntityIds())
        assertTrue(restored.alreadyMaterialized("a"))
        assertFalse(restored.alreadyMaterialized("b"))
        assertTrue(restored.acceptsMaterializedEntity("a", first))
        assertFalse(restored.acceptsMaterializedEntity("a", second))
        assertFalse(restored.rememberMaterializedEntities(mapOf("a" to second, "b" to third)))
        assertFalse(restored.rememberMaterializedEntities(mapOf("b" to first)))
        assertEquals(mapOf("a" to first), restored.materializedEntityIds)
        restored.defeatedMemberIds += "a"
        assertFalse(restored.acceptsMaterializedEntity("a", first))
    }

    @Test fun `legacy acknowledged member retains placement without invented UUID`() {
        val invasion = invasion()
        invasion.waves[0].materializedMembers = 1
        assertTrue(invasion.alreadyMaterialized("a"))
        assertFalse(invasion.alreadyMaterialized("b"))
        assertTrue(invasion.acceptsMaterializedEntity("a", first))
        assertTrue(invasion.materializedEntityIds.isEmpty())
        assertFalse(invasion.rememberMaterializedEntities(mapOf("unknown" to first)))
        assertFalse(invasion.rememberMaterializedEntities(mapOf("a" to "not an ID")))
    }
}
